// Optional integration test with the official Miniflare 5 workerd runtime.
// Run via documented command; not part of dependency-free node tests.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';

const { Miniflare } = await import(process.env.MINIFLARE_MODULE
  ? pathToFileURL(process.env.MINIFLARE_MODULE).href : 'miniflare');
const name = 'codexcredits-sync-test';
const id = n => n.toString(16).padStart(64, '0');
const secret = id(42); // fixture only, never a production credential
const files = ['index.mjs','routes.mjs','coordinator.mjs','protocol.mjs'];
const modules = Object.fromEntries(files.map(file => [
  file, {type:'esm',contents:fs.readFileSync(new URL('../'+file,import.meta.url),'utf8')}
]));
const mf = new Miniflare({
  telemetry:{enabled:false}, enableDevRegistry:false, host:'127.0.0.1',port:0,
  workers:[{config:{
    name, compatibilityDate:'2026-12-25',
    manifest:{mainModule:'index.mjs',modulesRoot:fileURLToPath(new URL('../',import.meta.url)),modules},
    env:{
      COORDINATOR:{type:'durable-object',worker:name,exportName:'SyncCoordinator'},
      SYNC_AUTH:{type:'text',value:secret}
    },
    exports:{SyncCoordinator:{type:'durable-object',storage:'sqlite'}}
  }}]
});
const pc={room:id(1),device:'pc',platform:'desktop'};
const phone={room:id(1),device:'phone',platform:'mobile'};
async function request(path, payload, auth=secret) {
  const r=await mf.dispatchFetch('https://test.invalid'+path,{
    method:'POST',headers:{'Authorization':'Bearer '+auth,'Content-Type':'application/json'},
    body:JSON.stringify(payload)
  });
  return {status:r.status,...await r.json()};
}
const exchange=(dev,extra={})=>request('/v1/exchange',{...dev,after:0,records:[],...extra});
const action=(dev,extra={})=>request('/v1/action',{...dev,id:id(77),kind:'five',op:'begin',...extra});
try {
  assert.equal((await request('/v1/exchange',{...pc,after:0,records:[]},id(41))).status,401);
  const base=await exchange(phone,{records:[{id:id(10),cipher:'record'}]});
  assert.equal(base.status,200);
  assert.equal(base.records.length,1);
  assert.equal(base.is_leader,true);
  const leader=await exchange(pc,{records:[{id:id(10),cipher:'duplicate'}]});
  assert.equal(leader.is_leader,true);
  assert.equal(leader.leader.epoch,base.leader.epoch+1);
  assert.equal(leader.records[0].cipher,'record');
  const snapshot=await exchange(pc,{snapshot:{epoch:leader.leader.epoch,version:0,cipher:'snapshot'}});
  assert.equal(snapshot.snapshot_accepted,true);
  assert.deepEqual(snapshot.snapshot,{version:1,cipher:'snapshot'});
  const stale=await exchange(phone,{snapshot:{epoch:base.leader.epoch,version:1,cipher:'stale'}});
  assert.equal(stale.snapshot_accepted,false);
  assert.deepEqual(stale.snapshot,snapshot.snapshot);
  const attempts=await Promise.all([
    action(pc,{proof:'initialproof'}),
    action(phone,{manual:true,id:id(78),proof:'initialproof'})
  ]);
  const winner=attempts.find(x=>x.granted);
  assert.equal(attempts.filter(x=>x.granted).length,1);
  const owner=winner.action.device==='pc'?pc:phone;
  await action(owner,{id:winner.action.id,op:'finish',status:'uncertain'});
  const pending=await exchange(pc);
  assert.equal(pending.action.status,'uncertain');
  assert.equal(pending.action.proof,'initialproof');
  const resolved=await action(pc,{id:winner.action.id,op:'resolve',status:'confirmed',proof:'verified'});
  assert.equal(resolved.ok,true);
  assert.equal(resolved.action,null);
  assert.equal((await action(pc,{id:winner.action.id})).granted,false);
  assert.deepEqual((await exchange({...phone,room:id(2)})).records,[]);
  assert.equal((await exchange(pc,{records:[{id:id(11),cipher:'a'.repeat(4097)}]})).status,400);
  assert.equal((await request('/v1/exchange',{...pc,after:0,records:[],unknown:'a'.repeat(513*1024)})).status,413);
  console.log('PASS: actual workerd HTTP, Durable Object RPC, SQLite state, authentication, room isolation, snapshot fencing, concurrent advisory claims, proof retention and request caps.');
} finally {
  await mf.dispose();
}
