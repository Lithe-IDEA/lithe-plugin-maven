// Real Maven + packaged SDK backend: native inheritance, a module override,
// local JAR compilation, external edits and cancellation-free process cleanup.
import assert from 'node:assert/strict';
import {createReport} from '../report.mjs';
import {capture} from './capture.mjs';
import {existsSync,mkdtempSync,readdirSync,realpathSync,mkdirSync,statSync,writeFileSync,readFileSync,renameSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join,resolve,relative,sep} from 'node:path';
import {runTool} from './process.mjs';
import {createHash} from 'node:crypto';
import {BackendClient,bounded} from './backend-client.mjs';
const scratch=realpathSync.native(mkdtempSync(join(tmpdir(),'lithe-maven-compiler-')));
const emptySettings=join(scratch,'empty-settings.xml');writeFileSync(emptySettings,'<settings/>');
const pkg=resolve(process.env.LITHE_TEST_PLUGIN_DIR??'dist/package/io.github.lithe-idea.maven-build');
const maven=process.env.MVN??'mvn';
const mavenSettings=['-gs',emptySettings,'-s',emptySettings];
const root=join(scratch,'workspace');mkdirSync(root);
const command=(tool,args,cwd=root)=>runTool(tool,args,{cwd,env:{...process.env,MAVEN_ARGS:''},timeout:120000});
const pom=(body)=>`<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>${body}</project>`;
const file=join(root,'pom.xml');
writeFileSync(file,pom('<groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version><packaging>pom</packaging><modules><module>a</module><module>b</module></modules><!-- keep-comment --><properties><privateToken>never-export-this</privateToken></properties><build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version><configuration><release>11</release><compilerArgs><arg>-parameters</arg></compilerArgs></configuration></plugin></plugins></build>'));
for(const name of ['a','b']) {mkdirSync(join(root,name,'src/main/java'),{recursive:true});writeFileSync(join(root,name,'pom.xml'),pom(`<parent><groupId>fixture</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>${name}</artifactId>`));writeFileSync(join(root,name,'src/main/java/Main.java'),'public class Main { public static void main(String[] args) { System.out.print("ok"); } }');}
for(const name of ['a','b']) {for(const directory of ['src/main/resources','src/test/java','src/test/resources','src/main/java/com/example/qa','src/main/java/com/_internal']) mkdirSync(join(root,name,directory),{recursive:true});writeFileSync(join(root,name,'src/main/java/com/example/qa/Probe.java'),'package com.example.qa; class Probe {}');writeFileSync(join(root,name,'src/main/java/com/_internal/Under.java'),'package com._internal; class Under {}');}
mkdirSync(join(root,'a/src/main/java/not-a-pkg/validpkg'),{recursive:true});writeFileSync(join(root,'a/src/main/java/not-a-pkg/validpkg/Ignored.java'),'class Ignored {}');
mkdirSync(join(root,'a/src/main/java/default'),{recursive:true});writeFileSync(join(root,'a/src/main/java/default/Keyword.java'),'class Keyword {}');
writeFileSync(join(root,'b/pom.xml'),Buffer.concat([Buffer.from([0xff,0xfe]),Buffer.from(readFileSync(join(root,'b/pom.xml'),'utf8'),'utf16le')]));
const digest=bytes=>'sha256:'+createHash('sha256').update(bytes).digest('hex');
let client;
const report=createReport('native-compiler');
const step=report.step;
const workspaceContext={contextID:'compiler',generation:1};
const workspaceReference={contextID:'compiler',generation:1};
const workspaceRoot={rootID:'r',name:'workspace',path:root};
function* walkFiles(directory,prefix=''){
 for(const entry of readdirSync(directory,{withFileTypes:true}).sort((a,b)=>a.name.localeCompare(b.name))){
  if(entry.name==='target'||entry.name.startsWith('.'))continue;
  const path=join(directory,entry.name),relativePath=prefix?`${prefix}/${entry.name}`:entry.name;
  if(entry.isDirectory())yield* walkFiles(path,relativePath);
  else if(entry.isFile())yield relativePath;
  }
}
const maskMatch=(mask,path)=>{
 const escaped=mask.replace(/[.+^${}()|[\]\\]/g,'\\$&').replaceAll('*','[^/]*').replaceAll('?','[^/]');
 return new RegExp(`^${escaped}$`).test(path.split('/').pop())||new RegExp(`^${escaped}$`).test(path);
};
const notFound=()=>{const error=new Error('not found');error.rpcCode=-32016;error.data={code:'plugin.host.notFound'};throw error;};
let directoryMarks;
let resolveDirectoryMarks;
const directoryMarksSeen=new Promise(resolve=>{resolveDirectoryMarks=resolve;});
const workspaceMethods=['lithe/host/workspace/listContexts','lithe/host/workspace/stat','lithe/host/workspace/readFile','lithe/host/workspace/watch','lithe/host/workspace/findFiles','lithe/host/workspace/setDirectoryMarks'];
const directoryHost={
 'lithe/host/getCapabilities':()=>({protocolVersion:0,backendAuthority:'local',services:{workspace:{methods:workspaceMethods,notifications:['lithe/host/workspace/didChangeContexts']}},limits:{pendingHostRequests:16,functionResultBytes:1048576,hostRequestBytes:1048576,hostResultBytes:1048576,errorMessageBytes:1024,errorDetailsBytes:4096,notificationBytes:65536}}),
 'lithe/host/workspace/listContexts':()=>({revision:1,contexts:[{...workspaceReference,name:'workspace',authority:{kind:'local'},folders:[workspaceRoot]}]}),
 'lithe/host/workspace/getFolders':()=>({folders:[workspaceRoot]}),
 'lithe/host/workspace/findFiles':(params)=>{
  const query=(params.query??'').toLowerCase();
  const matches=[...walkFiles(root)].filter(path=>(!query||path.toLowerCase().includes(query))&&(!params.fileMask||maskMatch(params.fileMask,path))).slice(0,params.limit??100).map(path=>({rootID:'r',path}));
  return {matches,nextCursor:null,isTruncated:false,source:'disk'};
 },
 'lithe/host/workspace/stat':(params)=>{
  const path=join(root,...params.resource.path.split('/'));
  if(!existsSync(path))notFound();
  const stat=statSync(path);
  return {resource:params.resource,kind:stat.isDirectory()?'directory':stat.isFile()?'file':'other',size:stat.size,modifiedMilliseconds:Math.floor(stat.mtimeMs)};
 },
 'lithe/host/workspace/readFile':(params)=>{
  const path=join(root,...params.resource.path.split('/'));
  if(!existsSync(path))notFound();
  const buffer=readFileSync(path);
  const base={resource:params.resource,source:'disk',byteCount:buffer.length,isTruncated:false,identity:{byteCount:buffer.length,modifiedMilliseconds:0}};
  try{return {...base,text:new TextDecoder('utf-8',{fatal:true}).decode(buffer),encoding:'utf8'};}catch{return {...base,base64:buffer.toString('base64')};}
 },
 'lithe/host/workspace/watch':()=>({subscriptionID:'workspace-watch'}),
 'lithe/host/workspace/setDirectoryMarks':(params)=>{directoryMarks=params;resolveDirectoryMarks();return {count:params.marks.length};},
 'lithe/host/subscriptions/dispose':()=>null,
};
async function model(){const output=join(scratch,'model.json');await command(maven,['-B','-ntp','-q',...mavenSettings,`-Dmaven.ext.class.path=${join(pkg,'lib/lithe-maven-extension.jar')}`,`-Dlithe.modelOutput=${output}`,'pre-clean']);const model=JSON.parse(readFileSync(output));for(const project of model.projects)project.path=relative(root,project.path).replaceAll('\\','/')||'.';return model;}
try{
 client=new BackendClient({java:process.env.LITHE_TEST_JAVA??'java',jar:join(pkg,'lib/lithe-maven-settings.jar'),args:[],hostRequests:directoryHost});
 await client.initialize(root,{functions:true});
 await step('Report Maven source, resource, test and package directories to the host',async()=>{await bounded(directoryMarksSeen,'Maven directory marks');const marks=new Map(directoryMarks.marks.map(mark=>[mark.path,mark.role]));for(const name of ['a','b']){assert.equal(marks.get(`${name}/src/main/java`),'sources');assert.equal(marks.get(`${name}/src/main/resources`),'resources');assert.equal(marks.get(`${name}/src/test/java`),'tests');assert.equal(marks.get(`${name}/src/test/resources`),'testResources');assert.equal(marks.get(`${name}/src/main/java/com`),'package');assert.equal(marks.get(`${name}/src/main/java/com/example`),'package');assert.equal(marks.get(`${name}/src/main/java/com/example/qa`),'package');assert.equal(marks.get(`${name}/src/main/java/com/_internal`),'package');}assert.equal(marks.has('a/src/main/java/not-a-pkg'),false);assert.equal(marks.has('a/src/main/java/not-a-pkg/validpkg'),false);assert.equal(marks.has('a/src/main/java/default'),false);assert.equal(marks.size,16);assert.equal(directoryMarks.context.contextID,'compiler');});
 let operation=0;
 const invoke=async(functionID,params)=>client.request('lithe/function/invoke',{functionID,operationID:`compiler-${++operation}`,params,context:{contextID:'compiler',generation:1}});
 const read=async(language='zh-CN')=>invoke('compiler.settings',{context:{language,builds:[{root:'.',options:{},tool:{executable:maven},model:await model()}]}});
 let snapshot;
 await step('Read actual Maven inheritance without modifying a POM or exposing private fields',async()=>{const original=readFileSync(file);snapshot=await read();assert.deepEqual(readFileSync(file),original);assert.equal(JSON.stringify(snapshot).includes('never-export-this'),false);assert.equal(snapshot.sources.length,3);assert.deepEqual(snapshot.sources.find(s=>s.path==='pom.xml').fields.find(f=>f.id==='arguments').effectiveValue,['-parameters']);for(const source of snapshot.sources)assert.equal(source.fields.find(f=>f.id==='target').effectiveValue,'11');assert.equal(snapshot.sources.find(s=>s.path==='a/pom.xml').fields.find(f=>f.id==='target').value,null);});
 await step('Save only module a bytecode override, compile and inspect the class header',async()=>{const source=snapshot.sources.find(s=>s.path==='a/pom.xml');const stage=join(scratch,'staged-pom.xml');writeFileSync(stage,'');const reply=await invoke('compiler.prepareSettings',{operation:'editSource',sourceID:source.id,revision:source.revision,values:{target:'8'},outputFile:stage});assert.equal(reply.revision,digest(readFileSync(stage)));assert.equal(readFileSync(join(root,'a/pom.xml'),'utf8').includes('<release>8</release>'),false,'backend must not publish');renameSync(stage,join(root,'a/pom.xml'));await command(maven,['-B','-ntp','-q',...mavenSettings,'compile']);assert.equal(readFileSync(join(root,'a/target/classes/Main.class')).readUInt16BE(6),52);assert.equal(readFileSync(join(root,'b/target/classes/Main.class')).readUInt16BE(6),55);snapshot=await read();assert.equal(snapshot.sources.find(s=>s.path==='a/pom.xml').fields.find(f=>f.id==='target').effectiveValue,'8');assert.equal(snapshot.sources.find(s=>s.path==='a/pom.xml').fields.find(f=>f.id==='target').inheritedValue,'11');assert.match(readFileSync(file,'utf8'),/keep-comment/);});
 capture('zh',snapshot);capture('en',await read('en'));
 await step('A local JAR is written as a native dependency and used by Maven compilation',async()=>{const dir=join(scratch,'jar');mkdirSync(dir);writeFileSync(join(dir,'Library.java'),'package fixture; public class Library { public static String value() { return "jar-ok"; } }');await command('javac',['--release','8','-d',dir,join(dir,'Library.java')]);const jar=join(scratch,'External Library.jar');await command('jar',['--create','--file',jar,'-C',dir,'fixture']);const source=snapshot.sources.find(s=>s.path==='a/pom.xml'),stage=join(scratch,'library-pom.xml');writeFileSync(stage,'');await invoke('compiler.prepareSettings',{operation:'editSource',sourceID:source.id,revision:source.revision,values:{libraries:[jar]},outputFile:stage});renameSync(stage,join(root,'a/pom.xml'));writeFileSync(join(root,'a/src/main/java/Main.java'),'public class Main { public static void main(String[] args) { System.out.print(fixture.Library.value()); } }');await command(maven,['-B','-ntp','-q',...mavenSettings,'compile']);assert.equal((await command('java',['-cp',join(root,'a/target/classes')+requirePathSeparator()+jar,'Main'])).toString(),'jar-ok');snapshot=await read();});
 await step('A changed POM and a removed staging file are rejected without overwriting project content',async()=>{const source=snapshot.sources.find(s=>s.path==='a/pom.xml');const original=readFileSync(join(root,'a/pom.xml'));writeFileSync(join(root,'a/pom.xml'),Buffer.concat([original,Buffer.from('\n<!-- external -->')]));const stage=join(scratch,'conflict.xml');writeFileSync(stage,'');await assert.rejects(invoke('compiler.prepareSettings',{operation:'editSource',sourceID:source.id,revision:source.revision,values:{target:'11'},outputFile:stage}));assert.equal(readFileSync(stage).length,0);assert.match(readFileSync(join(root,'a/pom.xml'),'utf8'),/external/);});
 await step('SDK successes distinguish native saves from read projections',async()=>{assert.equal(client.diagnostics.some(f=>f.operation==='compiler.settings'&&f.kind==='operationFinished'),false);assert.equal(client.diagnostics.some(f=>f.operation==='compiler.prepareSettings'&&f.kind==='operationFinished'),true);assert.equal(JSON.stringify(client.diagnostics).includes('never-export-this'),false);});
 assert.equal(await client.close(),0);client=undefined;
}finally{
 if(client){client.kill();await bounded(client.exited,'compiler backend cleanup');}
 report.write();rmSync(scratch,{recursive:true,force:true});
}
function requirePathSeparator(){return process.platform==='win32'?';':':';}
