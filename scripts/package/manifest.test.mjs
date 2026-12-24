import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const manifest = JSON.parse(readFileSync('io.github.lithe-idea.maven-build/plugin.json', 'utf8'));

test('plugin manifest declares canonical java tool definition matching Java Support', () => {
  assert.equal(manifest.requires?.toolDefinitions, 1);
  assert.ok(manifest.requiresTools?.includes('java'), 'requiresTools must include java');
  assert.ok(
    manifest.requiresTools?.includes('io.github.lithe-idea.maven-build:java'),
    'requiresTools must include io.github.lithe-idea.maven-build:java',
  );

  const definitions = Array.isArray(manifest.toolDefinitions) ? manifest.toolDefinitions : [];
  const byId = new Map(definitions.map((entry) => [entry.id, entry]));

  const java = byId.get('java');
  assert.ok(java, 'toolDefinitions must declare canonical java');
  assert.equal(java.displayName, 'JDK');
  assert.equal(java.category, 'runtime');
  assert.equal(java.audience, 'user');
  assert.equal(java.homeVariable, 'JAVA_HOME');

  const exports = new Map((java.exports ?? []).map((entry) => [entry.name, entry.value]));
  assert.equal(exports.get('JAVA_HOME'), '${home}');
  assert.equal(exports.get('LITHE_JAVA_PATH'), '${executable}');
  assert.ok(java.pathPrepend?.includes('${home}/bin'), 'pathPrepend must include ${home}/bin');

  const layouts = java.executableLayouts ?? [];
  assert.ok(
    layouts.some((l) => l.path === 'bin/java' && l.platforms?.includes('macos') && l.platforms?.includes('linux')),
    'executableLayouts must include bin/java for macos and linux',
  );
  assert.ok(
    layouts.some((l) => l.path === 'bin/java.exe' && l.platforms?.includes('windows')),
    'executableLayouts must include bin/java.exe for windows',
  );

  const executables = java.executables ?? [];
  assert.ok(
    executables.some((c) => c.kind === 'setting' && c.layer === 'project'),
    'executables must include project setting candidate',
  );
  assert.ok(
    executables.some((c) => c.kind === 'setting' && c.layer === 'global'),
    'executables must include global setting candidate',
  );
  assert.ok(
    executables.some((c) => c.kind === 'environment' && c.variable === 'JAVA_HOME' && c.platforms?.includes('macos') && c.platforms?.includes('linux')),
    'executables must include macos/linux JAVA_HOME candidate',
  );
  assert.ok(
    executables.some((c) => c.kind === 'environment' && c.variable === 'JAVA_HOME' && c.platforms?.includes('windows')),
    'executables must include windows JAVA_HOME candidate',
  );
  assert.ok(
    executables.some((c) => c.kind === 'command' && c.command === 'java'),
    'executables must include java command candidate',
  );
  assert.ok(
    executables.some((c) => c.kind === 'toolchain' && c.scope === 'installed'),
    'executables must include installed toolchain candidate',
  );

  assert.deepEqual(java.version, {
    arguments: ['-version'],
    pattern: 'version \\"(?:1\\.)?(\\d+(?:\\.\\d+)*)',
  });
  assert.ok(Array.isArray(java.homeLayouts) && java.homeLayouts.length > 0, 'homeLayouts must be non-empty');
  assert.ok(Array.isArray(java.discovery) && java.discovery.length > 0, 'discovery must be non-empty');
  assert.deepEqual(java.commands, ['java']);
  assert.deepEqual(java.wrappers, []);
  assert.deepEqual(java.launch, ['${executable}', '${runtimeArguments}', '-jar', '${entry}', '${arguments}']);

  assert.ok(
    byId.has('io.github.lithe-idea.maven-build:java'),
    'toolDefinitions must keep io.github.lithe-idea.maven-build:java',
  );
  assert.ok(
    byId.has(manifest.buildSystems[0].provider.launch.tool),
    `provider launch tool ${manifest.buildSystems[0].provider.launch.tool} must be declared in toolDefinitions`,
  );
  assert.ok(
    byId.has(manifest.backend.launch.tool),
    `backend launch tool ${manifest.backend.launch.tool} must be declared in toolDefinitions`,
  );
});
