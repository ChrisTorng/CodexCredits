import { test } from 'node:test';
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { createHash } from 'node:crypto';
import { Coordinator } from '../coordinator.mjs';
import { parseRequest, authorized, limitedJson, ProtocolError } from '../protocol.mjs';

function storage(db = new DatabaseSync(':memory:')) {
  return {
    sql: { exec(q, ...args) {
      const stmt = db.prepare(q);
      const rows = stmt.columns().length ? stmt.all(...args) : (stmt.run(...args), []);
      return {toArray: () => rows.map(row => ({...row}))};
    }},
    transactionSync(fn) {
      db.exec('BEGIN IMMEDIATE');
      try { const result = fn(); db.exec('COMMIT'); return result; }
      catch (error) { db.exec('ROLLBACK'); throw error; }
    }
  };
}
const id = n => n.toString(16).padStart(64,'0');
const desktop = {room:id(1), device:'desktop-1', platform:'desktop'};
const phone = {room:id(1), device:'mobile-1', platform:'mobile'};
const exchange = (c, d, time, opts = {}) => c.exchange({...d,after:0,records:[],...opts},time);
const action = (c, d, time, opts = {}) => c.action({...d,id:id(44),kind:'five',op:'begin',...opts},time);
const record = n => ({id:id(n),cipher:'ciphertext-'+n});

test('desktop preempts mobile, phone stays follower until expiry, epoch fences stale snapshots',()=>{
  const c = new Coordinator(storage());
  const m = exchange(c,phone,1000);
  assert.equal(m.is_leader,true);
  const uploaded = exchange(c,phone,1001,{snapshot:{epoch:m.leader.epoch,version:0,cipher:'first'}});
  assert.equal(uploaded.snapshot_accepted,true);
  const d = exchange(c,desktop,1002);
  assert.equal(d.is_leader,true);
  assert.equal(d.leader.epoch,2);
  assert.deepEqual(d.snapshot,{version:1,cipher:'first'});
  const stale = exchange(c,phone,1003,{snapshot:{epoch:1,version:1,cipher:'bad'},records:[record(1)]});
  assert.equal(stale.is_leader,false);
  assert.equal(stale.snapshot_accepted,false);
  assert.equal(stale.records.length,1);
  const good = exchange(c,desktop,1004,{snapshot:{epoch:2,version:1,cipher:'second'}});
  assert.equal(good.snapshot_accepted,true);
  assert.equal(exchange(c,phone,1303).is_leader,false);
  const recovered = exchange(c,phone,1304);
  assert.equal(recovered.is_leader,true);
  assert.equal(recovered.leader.epoch,3);
  assert.deepEqual(recovered.snapshot,{version:2,cipher:'second'});
  assert.equal(exchange(c,phone,1305,{snapshot:{epoch:3,version:1,cipher:'stale'}}).snapshot_accepted,false);
});
test('incremental append, conflicting retry does not overwrite, pages ordered',()=>{
  const c = new Coordinator(storage());
  const a = exchange(c,desktop,1,{records:Array.from({length:100},(_,n)=>record(n+1))});
  assert.equal(a.records.length,100);
  const b = exchange(c,phone,2,{records:[{id:id(1),cipher:'conflict'},record(101)]});
  assert.equal(b.records[0].cipher,'ciphertext-1');
  assert.equal(b.more,true);
  const page = exchange(c,phone,3,{after:b.cursor});
  assert.deepEqual(page.records,[{seq:101,...record(101)}]);
  assert.equal(page.more,false);
  assert.equal(exchange(c,phone,4,{after:page.cursor}).records.length,0);
});
test('advisory mutex survives restart, excludes simultaneous claims, expires to uncertain and never clears a newer lock',async()=>{
  const db = storage();
  let c = new Coordinator(db);
  exchange(c,phone,10);
  const claims = await Promise.all([
    Promise.resolve().then(()=>action(c,phone,11,{proof:'initialproof'})),
    Promise.resolve().then(()=>action(c,desktop,11,{id:id(45),manual:true})),
    Promise.resolve().then(()=>action(c,phone,11))
  ]);
  assert.equal(claims.filter(x=>x.granted).length,1);
  let d = exchange(c,desktop,12);
  assert.equal(d.is_leader,false);
  assert.equal(d.action.status,'pending');
  c = new Coordinator(db);
  d = exchange(c,desktop,130);
  assert.equal(d.is_leader,false);
  assert.equal(d.action.id,id(44));
  d = exchange(c,desktop,131);
  assert.equal(d.is_leader,true);
  assert.equal(d.action.status,'uncertain');
  assert.equal(d.action.advisory_active,false);
  assert.equal(d.action.proof,'initialproof');
  assert.equal(c.read('SELECT status,proof FROM actions WHERE id=?',id(44))[0].status,'uncertain');
  assert.equal(c.read('SELECT status,proof FROM actions WHERE id=?',id(44))[0].proof,'initialproof');
  assert.equal(action(c,desktop,132,{id:id(45)}).granted,true);
  assert.equal(action(c,desktop,133,{op:'finish',status:'confirmed'}).ok,false);
  assert.equal(action(c,phone,134,{op:'finish',status:'confirmed',proof:'freshproof'}).ok,true);
  assert.equal(exchange(c,desktop,135).action.id,id(45));
  assert.equal(action(c,desktop,136,{op:'finish',status:'confirmed',id:id(45)}).ok,true);
  assert.equal(action(c,desktop,137).granted,false);
});
test('manual follower can acquire mutex but auto follower cannot',()=>{
  const c = new Coordinator(storage());
  exchange(c,desktop,100);
  assert.equal(action(c,phone,101).reason,'not_leader');
  assert.equal(action(c,phone,102,{manual:true}).granted,true);
  assert.equal(action(c,desktop,103,{id:id(99),kind:'banked'}).reason,'action_pending');
  assert.equal(action(c,phone,104,{op:'finish',status:'not_sent'}).ok,true);
  assert.equal(action(c,desktop,105,{id:id(99),kind:'banked'}).granted,true);
});
test('capacity cap applies without scans or destructive pruning and rolls back partial batch',()=>{
  const c = new Coordinator(storage(), 2);
  exchange(c,desktop,1,{records:[record(1)]});
  assert.throws(()=>exchange(c,desktop,2,{records:[record(2),record(3)]}),{code:'record_capacity_reached'});
  assert.equal(exchange(c,desktop,3).records.length,1);
  assert.equal(action(c,desktop,4).granted,true);
  assert.throws(()=>exchange(c,desktop,5,{records:[record(2)]}),{code:'record_capacity_reached'});
  assert.equal(exchange(c,desktop,6,{records:[record(1)]}).records.length,1);
  assert.equal(action(c,desktop,7,{op:'finish',status:'confirmed'}).ok,true);
  assert.equal(action(c,desktop,8,{id:id(9)}).reason,'action_capacity_reached');
});
test('isolated object stores keep separate history, action and leadership',()=>{
  const a = new Coordinator(storage());
  const b = new Coordinator(storage());
  exchange(a,desktop,1,{records:[record(1)]});
  action(a,desktop,2);
  const response = exchange(b,{...phone,room:id(2)},3);
  assert.deepEqual(response.records,[]);
  assert.equal(response.is_leader,true);
  assert.equal(response.action,null);
});
test('protocol rejects bad credentials and caps body, snapshot, records and proof',async()=>{
  assert.equal(authorized('Bearer '+id(1),id(1)),true);
  assert.equal(authorized('Bearer '+id(1),id(2)),false);
  assert.equal(authorized('Bearer '+id(1),undefined),false);
  assert.equal(authorized('Bearer '+id(1).toUpperCase()+'x',id(1)),false);
  const body={...desktop,after:0,records:[record(1)]};
  assert.deepEqual(parseRequest('/v1/exchange',body),body);
  assert.throws(()=>parseRequest('/v1/exchange',{...body,extra:'oauth'}), ProtocolError);
  assert.throws(()=>parseRequest('/v1/exchange',{...body,records:[{...record(1),cipher:'a'.repeat(4097)}]}), ProtocolError);
  assert.throws(()=>parseRequest('/v1/exchange',{...body,records:Array(101).fill(record(1))}), ProtocolError);
  assert.throws(()=>parseRequest('/v1/exchange',{...body,snapshot:{epoch:1,version:0,cipher:'a'.repeat(65537)}}), ProtocolError);
  assert.throws(()=>parseRequest('/v1/action',{...desktop,id:id(44),kind:'five',op:'resolve',status:'confirmed'}), ProtocolError);
  await assert.rejects(limitedJson(new Request('https://x.test',{method:'POST',body:'a'.repeat(512*1024+1)})),{code:'body_too_large'});
  assert.deepEqual(await limitedJson(new Request('https://x.test',{method:'POST',body:JSON.stringify(body)})),body);
});

test('action proof survives pending and uncertain, and a not_sent ID never reacquires',()=>{
  const c = new Coordinator(storage());
  const pending = action(c,desktop,10,{proof:'initialproof'});
  assert.equal(pending.action.proof,'initialproof');
  assert.equal(action(c,desktop,11,{op:'finish',status:'uncertain'}).action.proof,'initialproof');
  const resolved = action(c,desktop,12,{op:'resolve',status:'not_sent',proof:'freshproof'});
  assert.equal(resolved.ok,true);
  assert.equal(resolved.action,null);
  assert.equal(action(c,desktop,13).reason,'already_not_sent');
  assert.equal(action(c,desktop,14,{id:id(99)}).granted,true);
  // A delayed retry for the previously finished id cannot release the new mutex.
  assert.equal(action(c,desktop,15,{op:'finish',status:'not_sent'}).ok,true);
  assert.equal(exchange(c,desktop,16).action.id,id(99));
});

test('Worker HTTP authentication denies admission before looking up rooms; authenticated room routes isolated', async () => {
  const {default: worker}=await import('../routes.mjs');
  let calls = 0;
  const rooms = new Map();
  const code = 'ab'.repeat(32);
  const sha = (text) => createHash('sha256').update(text).digest('hex');
  const auth = sha('CodexCredits sync v1 auth\0'+code);
  const room = account => sha('CodexCredits sync v1 room\0'+account+'\0'+code);
  const env = {SYNC_AUTH:auth,COORDINATOR:{getByName(room) {
    calls++;
    if (!rooms.has(room)) rooms.set(room,new Coordinator(storage()));
    const c=rooms.get(room);
    return {exchange(req){return {result:c.exchange(req,100)}}, action(req){return {result:c.action(req,100)}}};
  }}};
  const invoke=(req,auth, path='/v1/exchange')=>worker.fetch(new Request('https://x.test'+path,{
    method:'POST',headers:{'content-type':'application/json',...(auth?{'authorization':'Bearer '+auth}:{})},
    body:JSON.stringify(req)
  }),env);
  const r1={...desktop,room:room('account-a'),after:0,records:[record(1)]};
  assert.equal((await invoke(r1,undefined)).status,401);
  assert.equal((await invoke(r1,id(41))).status,401);
  assert.equal(calls,0);
  assert.equal((await invoke({...r1,room:'not-opaque'},auth)).status,400);
  assert.equal(calls,0);
  const accepted=await invoke(r1,auth);
  assert.equal(accepted.status,200);
  assert.equal(accepted.headers.get('cache-control'),'no-store');
  assert.equal((await accepted.json()).records.length,1);
  const same=await invoke({...phone,room:room('account-a'),after:0,records:[]},auth);
  const shared=await same.json();
  assert.equal(shared.records.length,1);
  assert.equal(shared.leader.platform,'desktop');
  assert.equal(shared.is_leader,false);
  const remote=await invoke({...phone,room:room('account-b'),after:0,records:[]},auth);
  const separate=await remote.json();
  assert.deepEqual(separate.records,[]);
  assert.equal(separate.snapshot,null);
  assert.equal(separate.action,null);
  assert.equal(separate.is_leader,true);
  assert.equal(rooms.size,2);
});

test('two devices converge on the full history after a multi-page backlog and an interrupted reply',()=>{
  const c=new Coordinator(storage());
  const common=Array.from({length:160},(_,i)=>record(i+1));
  const a={...desktop,local:new Map(common.map(x=>[x.id,x.cipher])),out:common.concat(Array.from({length:434},(_,i)=>record(1001+i))),cursor:0};
  const b={...phone,local:new Map(common.map(x=>[x.id,x.cipher])),out:common.concat(Array.from({length:850},(_,i)=>record(2001+i))),cursor:0};
  const expected = new Set([...a.out,...b.out].map(x=>x.id));
  let now=10, requests=0;
  function drain(client,loseFirst=false){
    let more;
    do {
      const batch=client.out.slice(0,100);
      const dev={room:client.room,device:client.device,platform:client.platform};
      const req={after:client.cursor,records:batch};
      let result=exchange(c,dev,now++,req);
      requests++;
      // A lost HTTP reply must not advance the local cursor or consume uploads.
      if(loseFirst){result=exchange(c,dev,now++,req);requests++;loseFirst=false;}
      for(const row of result.records)client.local.set(row.id,row.cipher);
      client.cursor=result.cursor;
      client.out.splice(0,batch.length);
      more=result.more || client.out.length>0;
      assert.ok(requests<80,'backlog must converge in bounded pages');
    }while(more);
  }
  drain(b,true);
  drain(a,true);
  drain(b);
  drain(a);
  assert.equal(a.local.size,expected.size);
  assert.equal(b.local.size,expected.size);
  assert.deepEqual(new Set(a.local.keys()),expected);
  assert.deepEqual(new Set(b.local.keys()),expected);
  assert.deepEqual(a.local,b.local);
  assert.equal(a.cursor,b.cursor);
  assert.equal(a.cursor,expected.size);
  const last=exchange(c,phone,now++,{after:b.cursor});
  assert.equal(last.more,false);
  assert.equal(last.records.length,0);
  assert.equal(last.leader.platform,'desktop');
  assert.equal(last.is_leader,false);
});
