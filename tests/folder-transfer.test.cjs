const test=require('node:test'), assert=require('node:assert/strict'), fs=require('node:fs');
test('redesigned app exposes controls and removes obsolete QR/Turbo assets',()=>{
 const html=fs.readFileSync('resources/index.html','utf8');
 for(const id of ['fileInput','folderBtn','noteBtn','conflictPolicy','conflictDialog','noteDialog','securityDialog','verificationWords','verifyButton','mismatchButton','progressBar','copyLink','codeExpiry','speedSparkline'])assert.match(html,new RegExp('id="'+id+'"'));
 assert.match(html,/src="app\.js\?v=10"/);assert.match(html,/src="hash\.js\?v=1"/);assert.doesNotMatch(html,/qrcode|turbo/i);assert.ok(!fs.existsSync('resources/qrcode.js'));
});
test('app.js avoids dangerous innerHTML/eval sinks',()=>{
 const script=fs.readFileSync('resources/app.js','utf8');
 assert.doesNotMatch(script,/\b(innerHTML|outerHTML|document\.write|eval)\b/);
});
test('Pages workflow validates and publishes only the public tunnel config',()=>{
 const yaml=fs.readFileSync('.github/workflows/pages.yml','utf8');assert.match(yaml,/workflow_dispatch/);assert.match(yaml,/lhr/);assert.match(yaml,/upload-pages-artifact/);assert.match(yaml,/resources\/hash\.js/);assert.doesNotMatch(yaml,/TURN_API_URL/);
});
test('adaptive transfer window grows and shrinks while respecting memory bounds',()=>{
 const vm=require('node:vm'), script=fs.readFileSync('resources/app.js','utf8');
 const source=script.slice(script.indexOf('  function adaptiveWindow('),script.indexOf('  async function waitForBuffer('));
 const create=vm.runInNewContext(source+'\nadaptiveWindow');
 for(const chunk of [16384,65508,250*1024]){
  const w=create(chunk),initial=w.size;assert.ok(w.max*(chunk+28)<=16*1024*1024);assert.ok(w.max<=256);
  for(let i=0;i<300;i++)w.observe(50,0);assert.ok(w.size>=initial);assert.equal(w.size,w.max);
  for(let i=0;i<200;i++)w.observe(3000,0);assert.ok(w.size<w.max);assert.ok(w.size>=Math.min(8,w.max));
 }
});
test('validPath rejects traversal, BiDi overrides, trailing dots/spaces, and Windows device names',()=>{
 const vm=require('node:vm'), script=fs.readFileSync('resources/app.js','utf8');
 const source=script.slice(script.indexOf('  function validPath('),script.indexOf('  async function directory('));
 const validPath=vm.runInNewContext(`const RESERVED_WIN=/^(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\.|$)/i;\nconst BIDI_CTRL=/[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]/;\n${source}\nvalidPath`);
 assert.deepEqual(validPath(['folder','photo.png']),['folder','photo.png']);
 for(const bad of [['..','a'],['.'],['a\x7fb'],['a\u202etxt'],['lead '],['trail '],['dot.'],['CON'],['nul.txt'],['COM1.log'],['LPT9']]){
  assert.throws(()=>validPath(bad),/Invalid path/,JSON.stringify(bad));
 }
});
test('bundled incremental SHA-256 matches standard vectors over multiple blocks',()=>{
 const vm=require('node:vm'), crypto=require('node:crypto'), script=fs.readFileSync('resources/hash.js','utf8');
 const context={window:{},Uint8Array,Uint32Array,ArrayBuffer,DataView,TextEncoder,globalThis:null};context.globalThis=context;vm.runInNewContext(script,context);
 for(const data of [Buffer.alloc(0),Buffer.from('abc'),Buffer.alloc(4*1024*1024+37,0xA5)]){
  const hash=context.window.VanillaWarpCreateSHA256();for(let i=0;i<data.length;i+=12345)hash.update(new Uint8Array(data.subarray(i,i+12345)));
  assert.equal(Buffer.from(hash.digest()).toString('hex'),crypto.createHash('sha256').update(data).digest('hex'));
 }
});
