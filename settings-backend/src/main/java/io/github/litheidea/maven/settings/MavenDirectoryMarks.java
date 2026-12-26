package io.github.litheidea.maven.settings;

import io.github.litheidea.plugin.sdk.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.function.Predicate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Publishes Maven source, resource and package folders to the host's directory
 * presentation. The backend owns no Maven model of its own: it reads the POMs
 * through the workspace service, keeps the facts bounded, and replaces the whole
 * mark set atomically after every scan.
 */
final class MavenDirectoryMarks implements AutoCloseable {
  private static final String SET_MARKS = "lithe/host/workspace/setDirectoryMarks";
  private static final String READ_DIRECTORY = "lithe/host/workspace/readDirectory";
  private static final String FIND_FILES = "lithe/host/workspace/findFiles";
  private static final String READ_FILE = "lithe/host/workspace/readFile";
  private static final String STAT = "lithe/host/workspace/stat";
  private static final String WATCH = "lithe/host/workspace/watch";
  private static final String NOTIFICATION = "notification";
  private static final int SEARCH_PAGE = 200;
  private static final int MARK_LIMIT = 500;
  private static final long HOST_TIMEOUT_SECONDS = 10;
  private static final long DEBOUNCE_MILLISECONDS = 200;
  private static final int MAX_SYNC_ATTEMPTS = 4;
  private static final long RETRY_BASE_MILLISECONDS = 250;
  private static final int FIND_FILES_ATTEMPTS = 2;
  private static final long FIND_FILES_ATTEMPT_SECONDS = 5;
  private static final long POM_SEARCH_SECONDS = 25;
  private static final int DIRECTORY_PAGE = 500;
  private static final int MAX_SCAN_DIRECTORIES = 3000;
  private static final int MAX_SCAN_DEPTH = 24;
  private static final Set<String> SKIP_DIRECTORIES =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList("target", "build", "node_modules", "dist", "out", ".git", ".idea")));

  private static final Set<String> JAVA_KEYWORDS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  "abstract",
                  "assert",
                  "boolean",
                  "break",
                  "byte",
                  "case",
                  "catch",
                  "char",
                  "class",
                  "const",
                  "continue",
                  "default",
                  "do",
                  "double",
                  "else",
                  "enum",
                  "extends",
                  "final",
                  "finally",
                  "float",
                  "for",
                  "goto",
                  "if",
                  "implements",
                  "import",
                  "instanceof",
                  "int",
                  "interface",
                  "long",
                  "native",
                  "new",
                  "package",
                  "private",
                  "protected",
                  "public",
                  "return",
                  "short",
                  "static",
                  "strictfp",
                  "super",
                  "switch",
                  "synchronized",
                  "this",
                  "throw",
                  "throws",
                  "transient",
                  "try",
                  "void",
                  "volatile",
                  "while",
                  "true",
                  "false",
                  "null",
                  "_")));

  private final Backend backend;
  private final ScheduledExecutorService executor;
  private final Object lock = new Object();
  private final Map<String, Workspace> workspaces = new HashMap<>();
  private final Set<String> unsupportedNotes = new HashSet<>();
  private volatile boolean closed;

  private static final class Workspace {
    final Map<String, Object> reference;
    final String rootId;
    final String rootPath;
    Host.Subscription watch;
    List<Map<String, Object>> sent;
    Set<String> watchPaths = Collections.emptySet();
    final Set<String> degraded = new HashSet<>();
    boolean syncScheduled;

    Workspace(Map<String, Object> reference, String rootId, String rootPath) {
      this.reference = reference;
      this.rootId = rootId;
      this.rootPath = rootPath;
    }
  }

  MavenDirectoryMarks(Backend backend) {
    this.backend = backend;
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "maven-directory-marks");
              thread.setDaemon(true);
              return thread;
            });
  }

  void start() {
    startWhenReady(0);
  }

  private void startWhenReady(int attempt) {
    if (closed) return;
    if (backend.negotiated().functions()) {
      scheduleAll(0);
      return;
    }
    if (attempt >= 100) return;
    executor.schedule(() -> startWhenReady(attempt + 1), 50, TimeUnit.MILLISECONDS);
  }

  void contextsChanged() {
    if (backend.negotiated().functions()) scheduleAll(0);
  }

  private void scheduleAll(long delayMilliseconds) {
    scheduleAll(delayMilliseconds, 0);
  }

  /**
   * The host workspace service can become ready after the backend protocol is
   * initialized. Retry bounded startup syncs before reporting a permanent
   * degradation so a transient listContexts failure does not leave marks stale.
   */
  private void scheduleAll(long delayMilliseconds, int attempt) {
    if (closed) return;
    executor.schedule(
        () -> {
          if (closed) return;
          try {
            syncAll();
          } catch (Throwable error) {
            if (closed || isCancelled(error)) return;
            if (attempt + 1 < MAX_SYNC_ATTEMPTS) {
              long backoff = Math.min(2000L, RETRY_BASE_MILLISECONDS << attempt);
              scheduleAll(backoff, attempt + 1);
              return;
            }
            reportGlobal("maven.directoryMarks.syncFailed");
          }
        },
        delayMilliseconds,
        TimeUnit.MILLISECONDS);
  }

  private void scheduleWorkspace(Workspace workspace) {
    if (closed) return;
    synchronized (lock) {
      if (workspace.syncScheduled) return;
      workspace.syncScheduled = true;
    }
    executor.schedule(
        () -> {
          synchronized (lock) {
            workspace.syncScheduled = false;
          }
          if (closed) return;
          try {
            syncWorkspace(workspace);
          } catch (Throwable error) {
            if (closed || isCancelled(error)) return;
            report(workspace, "maven.directoryMarks.syncFailed", null);
          }
        },
        DEBOUNCE_MILLISECONDS,
        TimeUnit.MILLISECONDS);
  }

  private void syncAll() throws Exception {
    Object listed = backend.host().workspace().listContexts().get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS).get("contexts");
    Map<String, Workspace> next = new HashMap<>();
    for (Object value : MavenSettings.list(listed)) {
      Map<String, Object> context = MavenSettings.object(value);
      Map<String, Object> authority = MavenSettings.object(context.get("authority"));
      if (!"local".equals(authority.get("kind"))) continue;
      List<?> folders = MavenSettings.list(context.get("folders"));
      if (folders.size() != 1) continue;
      Map<String, Object> folder = MavenSettings.object(folders.get(0));
      String rootId = MavenSettings.text(folder.get("rootID"));
      String rootPath = MavenSettings.text(folder.get("path"));
      String contextId = MavenSettings.text(context.get("contextID"));
      if (contextId.isEmpty() || rootId.isEmpty() || rootPath.isEmpty()) continue;
      Map<String, Object> reference = new LinkedHashMap<>();
      reference.put("contextID", contextId);
      reference.put("generation", context.get("generation"));
      synchronized (lock) {
        Workspace existing = workspaces.get(contextId);
        if (existing != null
            && existing.rootId.equals(rootId)
            && Objects.equals(existing.reference.get("generation"), reference.get("generation"))) {
          next.put(contextId, existing);
          continue;
        }
        if (existing != null) disposeWatch(existing);
        next.put(contextId, new Workspace(reference, rootId, rootPath));
      }
    }
    List<Workspace> removed = new ArrayList<>();
    List<Workspace> current;
    synchronized (lock) {
      for (Map.Entry<String, Workspace> entry : workspaces.entrySet()) {
        if (!next.containsKey(entry.getKey())) removed.add(entry.getValue());
      }
      workspaces.clear();
      workspaces.putAll(next);
      current = new ArrayList<>(workspaces.values());
    }
    for (Workspace workspace : removed) disposeWatch(workspace);
    for (Workspace workspace : current) {
      ensureWatch(workspace);
      scheduleWorkspace(workspace);
    }
  }

  private void ensureWatch(Workspace workspace) {
    if (workspace.watch != null || !supports(WATCH)) return;
    Map<String, Object> resource = resource(workspace.rootId, "");
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("resource", resource);
    params.put("recursive", true);
    try {
      workspace.watch =
          backend
              .host()
              .workspace()
              .watch(
                  workspace.reference,
                  params,
                  event -> {
                    if (!closed && watchEventIsRelevant(workspace, event)) scheduleWorkspace(workspace);
                  })
              .get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (Throwable error) {
      if (!isExpected(error)) report(workspace, "maven.directoryMarks.watchFailed", null);
    }
  }

  private boolean watchEventIsRelevant(Workspace workspace, Host.Event event) {
    if (event.gap() || !(event.event() instanceof Map)) return true;
    Map<String, Object> value = MavenSettings.object(event.event());
    if (Boolean.TRUE.equals(value.get("requiresRescan"))) return true;
    List<?> changed = MavenSettings.list(value.get("changedPaths"));
    if (changed.isEmpty()) return true;
    List<Map<String, Object>> marks;
    synchronized (lock) {
      marks = workspace.sent == null ? Collections.emptyList() : new ArrayList<>(workspace.sent);
    }
    for (Object item : changed) {
      String path = MavenSettings.text(item);
      String lower = path.toLowerCase(Locale.ROOT);
      if (lower.endsWith("pom.xml") || lower.endsWith(".java")) return true;
      if (path.equals("src") || path.startsWith("src/") || path.contains("/src/")) return true;
      for (Map<String, Object> mark : marks) {
        String role = MavenSettings.text(mark.get("role"));
        if ("package".equals(role)) continue;
        String marked = MavenSettings.text(mark.get("path"));
        if (path.equals(marked) || path.startsWith(marked + "/") || marked.startsWith(path + "/")) return true;
      }
      synchronized (lock) {
        for (String marked : workspace.watchPaths) {
          if (!marked.isEmpty()
              && (path.equals(marked) || path.startsWith(marked + "/") || marked.startsWith(path + "/"))) return true;
        }
      }
    }
    return false;
  }

  private void disposeWatch(Workspace workspace) {
    Host.Subscription watch = workspace.watch;
    workspace.watch = null;
    if (watch != null) watch.dispose();
  }

  private boolean supports(String method) {
    try {
      return backend.host().supports(method).get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (Throwable error) {
      return false;
    }
  }

  private void syncWorkspace(Workspace workspace) throws Exception {
    if (!supports(SET_MARKS)) {
      synchronized (unsupportedNotes) {
        if (unsupportedNotes.add("setDirectoryMarks")) {
          reportGlobal("maven.directoryMarks.unsupported");
        }
      }
      return;
    }
    Scan scan = scan(workspace);
    if (!scan.complete) return;
    synchronized (lock) {
      workspace.watchPaths = new HashSet<>(scan.watchPaths);
    }
    List<Map<String, Object>> marks = new ArrayList<>();
    for (Map.Entry<String, String> entry : scan.roles.entrySet()) {
      Map<String, Object> mark = new LinkedHashMap<>();
      mark.put("path", entry.getKey());
      mark.put("role", entry.getValue());
      marks.add(mark);
      if (marks.size() >= MARK_LIMIT) {
        report(workspace, "maven.directoryMarks.truncated", (long) scan.roles.size());
        break;
      }
    }
    boolean changed;
    synchronized (lock) {
      changed = !Objects.equals(workspace.sent, marks);
    }
    if (!changed || (marks.isEmpty() && workspace.sent == null)) return;
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("marks", marks);
    try {
      backend
          .host()
          .request(SET_MARKS, withContext(workspace.reference, params))
          .get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      synchronized (lock) {
        workspace.sent = new ArrayList<>(marks);
      }
      clearRecovered(workspace);
    } catch (Throwable error) {
      if (!isExpected(error)) report(workspace, "maven.directoryMarks.markFailed", (long) marks.size());
    }
  }

  private Scan scan(Workspace workspace) {
    Scan scan = new Scan();
    List<String> poms;
    try {
      poms = findPomFiles(workspace);
    } catch (Throwable error) {
      if (!isCancelled(error) && !isExpected(error)) {
        report(workspace, "maven.directoryMarks.searchFailed", 1L);
      }
      scan.complete = false;
      return scan;
    }
    Map<String, Pom> modules = new LinkedHashMap<>();
    for (String pomPath : poms) {
      if (pomPath.startsWith("target/") || pomPath.contains("/target/")) continue;
      try {
        Map<String, Object> file = readWorkspaceFile(workspace, pomPath);
        if (Boolean.TRUE.equals(file.get("isTruncated"))) {
          report(workspace, "maven.directoryMarks.pomTruncated", 1L);
          continue;
        }
        byte[] bytes;
        Object text = file.get("text");
        Object base64 = file.get("base64");
        if (text instanceof String) {
          bytes = ((String) text).getBytes(StandardCharsets.UTF_8);
        } else if (base64 instanceof String) {
          bytes = Base64.getDecoder().decode((String) base64);
        } else {
          report(workspace, "maven.directoryMarks.pomInvalid", 1L);
          continue;
        }
        String modulePath = parentPath(pomPath);
        modules.put(modulePath, Pom.parse(bytes));
      } catch (Throwable error) {
        if (!isExpected(error)) report(workspace, "maven.directoryMarks.pomInvalid", 1L);
      }
    }
    LinkedHashMap<String, String> roles = new LinkedHashMap<>();
    for (Map.Entry<String, Pom> module : modules.entrySet()) {
      for (Root root : module.getValue().roots) {
        String path = normalizeWorkspacePath(workspace.rootPath, module.getKey(), root.path);
        if (path == null) continue;
        scan.watchPaths.add(path);
        if (path.isEmpty() || path.length() > 1024 || !directoryExists(workspace, path)) continue;
        putRole(roles, path, root.role);
      }
    }
    List<String> sourceRoots = new ArrayList<>();
    for (Map.Entry<String, String> entry : roles.entrySet()) {
      if ("sources".equals(entry.getValue()) || "tests".equals(entry.getValue())) {
        sourceRoots.add(entry.getKey());
      }
    }
    sourceRoots.sort(Comparator.comparingInt(String::length).reversed());
    List<String> javaFiles;
    if (sourceRoots.isEmpty()) {
      javaFiles = Collections.emptyList();
    } else {
      try {
        javaFiles = findJavaFiles(workspace, sourceRoots);
      } catch (Throwable error) {
        if (!isCancelled(error) && !isExpected(error)) {
          report(workspace, "maven.directoryMarks.searchFailed", 1L);
        }
        scan.complete = false;
        return scan;
      }
    }
    for (String javaFile : javaFiles) {
      String directory = parentPath(javaFile);
      String owner = null;
      for (String candidate : sourceRoots) {
        if (directory.startsWith(candidate + "/")) {
          owner = candidate;
          break;
        }
      }
      if (owner == null) continue;
      String relative = directory.substring(owner.length() + 1);
      String current = owner;
      for (String segment : relative.split("/")) {
        if (!isPackageSegment(segment)) break;
        current = current + "/" + segment;
        putRole(roles, current, "package");
      }
    }
    scan.roles.putAll(roles);
    return scan;
  }

  /**
   * Package marks only matter under declared source roots. When the host exposes
   * readDirectory, walk only deduplicated outermost source roots so nested roots
   * are scanned once without violating findFiles's root-only resource contract.
   */
  private List<String> findJavaFiles(Workspace workspace, List<String> sourceRoots)
      throws Exception {
    if (!supports(READ_DIRECTORY)) {
      return findFiles(workspace, ".java", "*.java", FIND_FILES_ATTEMPT_SECONDS, FIND_FILES_ATTEMPTS);
    }
    try {
      return findJavaFilesByDirectory(workspace, outermostRoots(sourceRoots));
    } catch (Throwable error) {
      if (isCancelled(error) || isExpected(error)) throw error;
      return findFiles(workspace, ".java", "*.java", FIND_FILES_ATTEMPT_SECONDS, FIND_FILES_ATTEMPTS);
    }
  }

  /**
   * Returns deduplicated roots that have no strict ancestor in {@code sourceRoots}.
   * Walking only outermost roots avoids redundant traversal while keeping package
   * attribution based on the deepest declared source root.
   */
  static List<String> outermostRoots(List<String> sourceRoots) {
    Set<String> unique = new LinkedHashSet<>();
    for (String root : sourceRoots) {
      if (root != null && !root.isEmpty()) unique.add(root);
    }
    List<String> result = new ArrayList<>();
    for (String root : unique) {
      boolean hasAncestor = false;
      for (String other : unique) {
        if (!other.equals(root) && root.startsWith(other + "/")) {
          hasAncestor = true;
          break;
        }
      }
      if (!hasAncestor) result.add(root);
    }
    return result;
  }

  /**
   * A workspace-wide file search can hit the host's disk deadline in large
   * multi-module repositories. When the host exposes readDirectory, walk only
   * Maven-relevant directories by name, which is bounded and avoids scanning
   * build output and dependency trees.
   */
  private List<String> findPomFiles(Workspace workspace) throws Exception {
    if (!supports(READ_DIRECTORY)) {
      return findFiles(workspace, "pom.xml", "pom.xml", POM_SEARCH_SECONDS, 1);
    }
    try {
      return findPomsByDirectory(workspace);
    } catch (Throwable error) {
      if (isCancelled(error) || isExpected(error)) throw error;
      return findFiles(workspace, "pom.xml", "pom.xml", POM_SEARCH_SECONDS, 1);
    }
  }

  private List<String> findPomsByDirectory(Workspace workspace) throws Exception {
    return walkDirectories(workspace, Collections.singletonList(""), "pom.xml"::equals);
  }

  private List<String> findJavaFilesByDirectory(Workspace workspace, List<String> sourceRoots)
      throws Exception {
    return walkDirectories(workspace, sourceRoots, name -> name.endsWith(".java"));
  }

  private List<String> walkDirectories(
      Workspace workspace, List<String> startDirectories, Predicate<String> matchFile)
      throws Exception {
    List<String> matches = new ArrayList<>();
    Queue<String[]> queue = new ArrayDeque<>();
    Set<String> visited = new HashSet<>();
    Set<String> queued = new HashSet<>();
    for (String start : startDirectories) {
      if (queued.add(start)) queue.add(new String[] {start, "0"});
    }
    while (!queue.isEmpty() && visited.size() < MAX_SCAN_DIRECTORIES) {
      checkNotClosed();
      String[] current = queue.poll();
      String directory = current[0];
      int depth = Integer.parseInt(current[1]);
      if (!visited.add(directory)) continue;
      Object cursor = null;
      do {
        checkNotClosed();
        Map<String, Object> page = readDirectoryPage(workspace, directory, cursor);
        for (Object value : MavenSettings.list(page.get("entries"))) {
          Map<String, Object> entry = MavenSettings.object(value);
          String name = MavenSettings.text(entry.get("name"));
          String path = entryPath(entry);
          String kind = MavenSettings.text(entry.get("kind"));
          if (name.isEmpty() || path.isEmpty()) continue;
          if ("file".equals(kind) && matchFile.test(name)) {
            matches.add(path);
          } else if ("directory".equals(kind)
              && depth < MAX_SCAN_DEPTH
              && !SKIP_DIRECTORIES.contains(name)
              && !name.startsWith(".")
              && queued.add(path)) {
            queue.add(new String[] {path, String.valueOf(depth + 1)});
          }
        }
        cursor = page.get("nextCursor");
      } while (cursor instanceof String && !((String) cursor).isEmpty());
    }
    if (!queue.isEmpty()) {
      report(workspace, "maven.directoryMarks.searchTruncated", (long) matches.size());
    }
    return matches;
  }

  private Map<String, Object> readDirectoryPage(Workspace workspace, String directory, Object cursor)
      throws Exception {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("resource", resource(workspace.rootId, directory));
    params.put("limit", DIRECTORY_PAGE);
    if (cursor instanceof String) params.put("cursor", cursor);
    return backend
        .host()
        .workspace()
        .readDirectory(workspace.reference, params)
        .get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private static String entryPath(Map<String, Object> entry) {
    Object resource = entry.get("resource");
    if (resource instanceof Map) {
      String path = MavenSettings.text(MavenSettings.object(resource).get("path"));
      if (!path.isEmpty()) return path;
    }
    return MavenSettings.text(entry.get("path"));
  }

  private List<String> findFiles(
      Workspace workspace, String query, String mask, long perAttemptSeconds, int attempts)
      throws Exception {
    if (!supports(FIND_FILES)) throw new PluginSdkError("sdk.host.unavailable", "Workspace search is unavailable.");
    List<String> paths = new ArrayList<>();
    Object cursor = null;
    do {
      checkNotClosed();
      Map<String, Object> params = new LinkedHashMap<>();
      params.put("resource", resource(workspace.rootId, ""));
      params.put("query", query);
      params.put("fileMask", mask);
      params.put("limit", SEARCH_PAGE);
      if (cursor instanceof String) params.put("cursor", cursor);
      Map<String, Object> page = findFilesPage(workspace, params, perAttemptSeconds, attempts);
      for (Object matchValue : MavenSettings.list(page.get("matches"))) {
        Map<String, Object> match = MavenSettings.object(matchValue);
        String matchPath = MavenSettings.text(match.get("path"));
        if (!matchPath.isEmpty()) paths.add(matchPath);
      }
      if (Boolean.TRUE.equals(page.get("isTruncated"))) {
        report(workspace, "maven.directoryMarks.searchTruncated", (long) paths.size());
      }
      cursor = page.get("nextCursor");
    } while (cursor instanceof String && !((String) cursor).isEmpty());
    return paths;
  }

  /**
   * A workspace-wide search can collide with the initial model sync and briefly
   * exceed a single host request deadline. Split the budget into short attempts
   * so one transient stall does not permanently degrade directory marks.
   */
  private Map<String, Object> findFilesPage(
      Workspace workspace, Map<String, Object> params, long seconds, int attempts) throws Exception {
    for (int attempt = 0; attempt < attempts; attempt++) {
      checkNotClosed();
      try {
        return backend
            .host()
            .workspace()
            .findFiles(workspace.reference, params)
            .get(seconds, TimeUnit.SECONDS);
      } catch (TimeoutException error) {
        if (attempt + 1 >= attempts) throw error;
        checkNotClosed();
        Thread.sleep(RETRY_BASE_MILLISECONDS);
      }
    }
    throw new TimeoutException("Workspace search timed out");
  }

  private Map<String, Object> readWorkspaceFile(Workspace workspace, String path) throws Exception {
    if (!supports(READ_FILE)) throw new PluginSdkError("sdk.host.unavailable", "Workspace file reads are unavailable.");
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("resource", resource(workspace.rootId, path));
    params.put("maximumBytes", 131072);
    return backend.host().workspace().readFile(workspace.reference, params).get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private boolean directoryExists(Workspace workspace, String path) {
    if (!supports(STAT)) return true;
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("resource", resource(workspace.rootId, path));
    try {
      Map<String, Object> stat =
          backend.host().workspace().stat(workspace.reference, params).get(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      return "directory".equals(stat.get("kind"));
    } catch (Throwable error) {
      if (hostCode(error).equals("plugin.host.notFound")) return false;
      if (!isExpected(error)) report(workspace, "maven.directoryMarks.statFailed", 1L);
      return false;
    }
  }

  private static Map<String, Object> resource(String rootId, String path) {
    Map<String, Object> resource = new LinkedHashMap<>();
    resource.put("rootID", rootId);
    resource.put("path", path);
    return resource;
  }

  private static Map<String, Object> withContext(Map<String, Object> context, Map<String, Object> params) {
    Map<String, Object> result = new LinkedHashMap<>(params);
    result.put("context", context);
    return result;
  }

  private static String parentPath(String path) {
    int slash = path.lastIndexOf('/');
    return slash < 0 ? "" : path.substring(0, slash);
  }

  private static void putRole(LinkedHashMap<String, String> roles, String path, String role) {
    String existing = roles.get(path);
    if (existing == null || rank(role) < rank(existing)) roles.put(path, role);
  }

  private static int rank(String role) {
    if ("sources".equals(role)) return 0;
    if ("tests".equals(role)) return 1;
    if ("resources".equals(role)) return 2;
    if ("testResources".equals(role)) return 3;
    if ("generated".equals(role)) return 4;
    if ("package".equals(role)) return 5;
    return 6;
  }

  static boolean isPackageSegment(String name) {
    if (name.isEmpty() || JAVA_KEYWORDS.contains(name) || !Character.isJavaIdentifierStart(name.codePointAt(0))) {
      return false;
    }
    for (int offset = 0; offset < name.length(); ) {
      int point = name.codePointAt(offset);
      if (!Character.isJavaIdentifierPart(point)) return false;
      offset += Character.charCount(point);
    }
    return true;
  }

  /** Resolves a Maven directory expression against a module, never escaping the workspace. */
  static String normalizeWorkspacePath(String workspaceRoot, String modulePath, String value) {
    if (value == null || value.trim().isEmpty()) return null;
    String input = value.trim().replace('\\', '/');
    String combined;
    if (input.startsWith("/") || input.matches("^[A-Za-z]:/.*")) {
      String root = workspaceRoot.replace('\\', '/');
      boolean windowsDrive = input.matches("^[A-Za-z]:/.*");
      boolean inside = windowsDrive
          ? input.toLowerCase(Locale.ROOT).startsWith(root.toLowerCase(Locale.ROOT) + "/")
          : input.startsWith(root + "/");
      if (!inside) return null;
      combined = input.substring(root.length() + 1);
    } else {
      combined = modulePath.isEmpty() ? input : modulePath + "/" + input;
    }
    LinkedList<String> parts = new LinkedList<>();
    for (String part : combined.split("/")) {
      if (part.isEmpty() || part.equals(".")) continue;
      if (part.equals("..")) {
        if (parts.isEmpty()) return null;
        parts.removeLast();
      } else {
        parts.add(part);
      }
    }
    return String.join("/", parts);
  }

  private void checkNotClosed() {
    if (closed) throw new CancellationException("Maven directory marks closed");
  }

  private boolean isCancelled(Throwable error) {
    if (closed) return true;
    Throwable current = error;
    while (current != null) {
      if (current instanceof CancellationException) return true;
      current = current.getCause();
    }
    return false;
  }

  private static boolean isExpected(Throwable error) {
    String code = hostCode(error);
    return "plugin.host.contextExpired".equals(code) || "plugin.host.permissionDenied".equals(code);
  }

  private static String hostCode(Throwable error) {
    Throwable current = error;
    while (current != null) {
      if (current instanceof HostError) return ((HostError) current).code();
      current = current.getCause();
    }
    return "";
  }

  private void reportGlobal(String code) {
    try {
      backend.diagnostics().degraded(NOTIFICATION, code, 1L);
    } catch (Throwable ignored) {
      // The diagnostics channel is already unavailable when the session is ending.
    }
  }

  private void report(Workspace workspace, String code, Long count) {
    synchronized (lock) {
      if (!workspace.degraded.add(code)) return;
    }
    try {
      backend.diagnostics().degraded(NOTIFICATION, code, count);
    } catch (Throwable ignored) {
      // The diagnostics channel is already unavailable when the session is ending.
    }
  }

  private void clearRecovered(Workspace workspace) {
    Set<String> codes;
    synchronized (lock) {
      codes = new HashSet<>(workspace.degraded);
      workspace.degraded.clear();
    }
    for (String code : codes) {
      try {
        backend.diagnostics().recovered(NOTIFICATION, code);
      } catch (Throwable ignored) {
        // The diagnostics channel is already unavailable when the session is ending.
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    executor.shutdownNow();
    List<Workspace> current;
    synchronized (lock) {
      current = new ArrayList<>(workspaces.values());
      workspaces.clear();
    }
    for (Workspace workspace : current) disposeWatch(workspace);
  }

  private static final class Scan {
    final LinkedHashMap<String, String> roles = new LinkedHashMap<>();
    final Set<String> watchPaths = new LinkedHashSet<>();
    boolean complete = true;
  }

  /** The directory facts of one raw POM. Interpolation covers Maven's basedir aliases and direct properties. */
  static final class Pom {
    final List<Root> roots;

    private Pom(List<Root> roots) {
      this.roots = roots;
    }

    static Pom parse(byte[] source) throws Exception {
      Document document = MavenSettings.parse(source);
      Element project = document.getDocumentElement();
      Element build = MavenSettings.child(project, "build");
      Map<String, String> properties = new HashMap<>();
      Element propertyValues = MavenSettings.child(project, "properties");
      if (propertyValues != null) {
        for (Node node = propertyValues.getFirstChild(); node != null; node = node.getNextSibling()) {
          if (node instanceof Element) {
            String name = node.getLocalName() == null ? node.getNodeName() : node.getLocalName();
            properties.put(name, node.getTextContent().trim());
          }
        }
      }
      List<Root> roots = new ArrayList<>();
      add(roots, value(build, "sourceDirectory", properties), "src/main/java", "sources");
      add(roots, value(build, "testSourceDirectory", properties), "src/test/java", "tests");
      Element resources = MavenSettings.child(build, "resources");
      List<String> resourceDirectories = directories(resources, "resource", properties);
      if (resourceDirectories.isEmpty()) resourceDirectories.add("src/main/resources");
      for (String directory : resourceDirectories) add(roots, directory, null, "resources");
      Element testResources = MavenSettings.child(build, "testResources");
      List<String> testResourceDirectories = directories(testResources, "testResource", properties);
      if (testResourceDirectories.isEmpty()) testResourceDirectories.add("src/test/resources");
      for (String directory : testResourceDirectories) add(roots, directory, null, "testResources");
      return new Pom(roots);
    }

    private static String value(Element build, String name, Map<String, String> properties) {
      Element element = MavenSettings.child(build, name);
      return element == null ? null : interpolate(element.getTextContent().trim(), properties);
    }

    private static List<String> directories(Element parent, String child, Map<String, String> properties) {
      List<String> result = new ArrayList<>();
      if (parent == null) return result;
      for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element)) continue;
        String name = node.getLocalName() == null ? node.getNodeName() : node.getLocalName();
        if (!child.equals(name)) continue;
        Element directory = MavenSettings.child((Element) node, "directory");
        if (directory != null) result.add(interpolate(directory.getTextContent().trim(), properties));
      }
      return result;
    }

    private static String interpolate(String value, Map<String, String> properties) {
      String result = value;
      for (int pass = 0; pass < 4; pass++) {
        String before = result;
        result = result.replace("${basedir}", ".").replace("${project.basedir}", ".").replace("${pom.basedir}", ".");
        for (Map.Entry<String, String> property : properties.entrySet()) {
          result = replaceBounded(result, "${" + property.getKey() + "}", property.getValue());
        }
        if (result.length() > 4096) throw new IllegalArgumentException("Maven directory expression is too large.");
        if (result.equals(before)) break;
      }
      return result;
    }

    private static String replaceBounded(String input, String needle, String value) {
      int index = 0;
      StringBuilder result = null;
      while (true) {
        int at = input.indexOf(needle, index);
        if (at < 0) break;
        if (result == null) result = new StringBuilder(Math.min(input.length() + value.length(), 4097));
        result.append(input, index, at).append(value);
        if (result.length() > 4096) throw new IllegalArgumentException("Maven directory expression is too large.");
        index = at + needle.length();
      }
      if (result == null) return input;
      result.append(input, index, input.length());
      if (result.length() > 4096) throw new IllegalArgumentException("Maven directory expression is too large.");
      return result.toString();
    }

    private static void add(List<Root> roots, String configured, String fallback, String role) {
      String path = configured == null || configured.isEmpty() ? fallback : configured;
      if (!path.contains("${")) roots.add(new Root(path, role));
    }
  }

  static final class Root {
    final String path;
    final String role;

    Root(String path, String role) {
      this.path = path;
      this.role = role;
    }
  }
}
