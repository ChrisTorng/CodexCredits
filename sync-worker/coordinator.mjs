import { MAX_RECORDS, MAX_ROWS, LEASE_SECONDS, ACTION_GRACE_SECONDS, ProtocolError } from './protocol.mjs';

export class Coordinator {
  constructor(storage, maxRows = MAX_ROWS) {
    this.storage = storage;
    this.maxRows = maxRows;
    storage.transactionSync(() => {
      this.read(`CREATE TABLE IF NOT EXISTS state (
        singleton INTEGER PRIMARY KEY CHECK(singleton=1),
        device TEXT, platform TEXT, expires_at INTEGER NOT NULL DEFAULT 0,
        epoch INTEGER NOT NULL DEFAULT 0, snapshot_version INTEGER NOT NULL DEFAULT 0,
        snapshot_cipher TEXT, record_count INTEGER NOT NULL DEFAULT 0,
        action_count INTEGER NOT NULL DEFAULT 0, active_action TEXT
      )`);
      this.read('INSERT OR IGNORE INTO state(singleton) VALUES(1)');
      this.read(`CREATE TABLE IF NOT EXISTS records(
        seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE, cipher TEXT NOT NULL
      )`);
      this.read(`CREATE TABLE IF NOT EXISTS actions(
        id TEXT PRIMARY KEY, kind TEXT NOT NULL, device TEXT NOT NULL,
        status TEXT NOT NULL, started_at INTEGER NOT NULL, proof TEXT
      )`);
      this.read("CREATE INDEX IF NOT EXISTS actions_recovery ON actions(status, started_at DESC)");
    });
  }
  read(q, ...args) { return this.storage.sql.exec(q, ...args).toArray(); }
  state() { return this.read('SELECT * FROM state WHERE singleton=1')[0]; }
  active(state = this.state()) {
    if (!state.active_action) return null;
    return this.read('SELECT id,kind,device,status,started_at,proof FROM actions WHERE id=?', state.active_action)[0] ?? null;
  }
  visibleAction(s, now) {
    const active = this.active(s);
    if (active) return {...active, advisory_active:true};
    // Bound recovery visibility to 15 min to avoid indefinitely prompting
    // clients to poll the official service for an old, unprovable outcome.
    const recent = this.read("SELECT id,kind,device,status,started_at,proof FROM actions WHERE status='uncertain' AND started_at>=? ORDER BY started_at DESC LIMIT 1",now-900)[0];
    return recent ? {...recent, advisory_active:false} : null;
  }
  leader(s) {
    if (!s.device) return null;
    return {device:s.device, platform:s.platform, expires_at:s.expires_at, epoch:s.epoch};
  }
  expireAction(s, now) {
    const active = this.active(s);
    if (active && active.started_at + ACTION_GRACE_SECONDS <= now) {
      // The lease is advisory, not proof of any external action outcome.
      // Keep the original id/proof forever; never infer confirmed/not_sent.
      this.read("UPDATE actions SET status='uncertain' WHERE id=?",active.id);
      this.read('UPDATE state SET active_action=NULL WHERE singleton=1 AND active_action=?',active.id);
      s.active_action = null;
    }
    return s;
  }
  heartbeat(s, req, now) {
    if (s.active_action) s = this.expireAction(s, now);
    if (!s.device || s.expires_at <= now ||
      (req.platform === 'desktop' && s.platform === 'mobile' && !s.active_action)) {
      this.read('UPDATE state SET device=?,platform=?,expires_at=?,epoch=epoch+1 WHERE singleton=1',
        req.device, req.platform, now + LEASE_SECONDS);
      return this.state();
    }
    if (s.device === req.device && s.platform === req.platform) {
      // Heartbeat on each request; one indexed singleton write, no historical scan.
      this.read('UPDATE state SET expires_at=? WHERE singleton=1', now + LEASE_SECONDS);
      s.expires_at = now + LEASE_SECONDS;
    }
    return s;
  }
  isLeader(s, req, now) {
    return s.device === req.device && s.platform === req.platform && s.expires_at > now;
  }
  exchange(req, now) {
    return this.storage.transactionSync(() => {
      let s = this.heartbeat(this.state(), req, now);
      const is_leader = this.isLeader(s, req, now);
      let inserted = 0;
      for (const row of req.records) {
        // Must use the unique id index before insert, including at capacity, so
        // retries of already accepted records continue to work.
        if (this.read('SELECT 1 FROM records WHERE id=?', row.id).length) continue;
        if (s.record_count + s.action_count + inserted >= this.maxRows)
          throw new ProtocolError('record_capacity_reached', 409);
        this.read('INSERT INTO records(id,cipher) VALUES (?,?)', row.id, row.cipher);
        inserted++;
      }
      if (inserted) this.read('UPDATE state SET record_count=record_count+? WHERE singleton=1', inserted);
      let snapshot_accepted;
      if (req.snapshot !== undefined) {
        snapshot_accepted = is_leader && req.snapshot.epoch === s.epoch &&
          req.snapshot.version === s.snapshot_version;
        if (snapshot_accepted) {
          this.read('UPDATE state SET snapshot_version=snapshot_version+1,snapshot_cipher=? WHERE singleton=1',
            req.snapshot.cipher);
          s.snapshot_version++;
          s.snapshot_cipher = req.snapshot.cipher;
        }
      }
      const page = this.read('SELECT seq,id,cipher FROM records WHERE seq>? ORDER BY seq LIMIT ?', req.after, MAX_RECORDS + 1);
      const more = page.length > MAX_RECORDS;
      const records = page.slice(0, MAX_RECORDS);
      return {
        server_time: now, leader: this.leader(s), is_leader, records,
        cursor: records.at(-1)?.seq ?? req.after, more,
        snapshot: s.snapshot_cipher === null ? null : {version:s.snapshot_version, cipher:s.snapshot_cipher},
        action: this.visibleAction(s,now),
        ...(snapshot_accepted === undefined ? {} : {snapshot_accepted})
      };
    });
  }
  action(req, now) {
    return this.storage.transactionSync(() => {
      const s = this.heartbeat(this.state(), req, now);
      const leader = this.isLeader(s, req, now);
      const active = this.active(s);
      if (req.op === 'begin') {
        const deny = reason => ({granted:false, reason, action:active});
        if (!req.manual && !leader) return deny('not_leader');
        if (active) return deny('action_pending');
        const prior = this.read('SELECT kind,status FROM actions WHERE id=?', req.id)[0];
        if (prior) {
          if (prior.kind !== req.kind) return deny('action_kind_mismatch');
          if (prior.status === 'confirmed') return deny('already_confirmed');
          // IDs are single-use, including not_sent. A delayed finish of a
          // prior attempt must never clear a newly acquired mutex.
          return deny(prior.status === 'not_sent' ? 'already_not_sent' : 'action_pending');
        }
        if (s.record_count + s.action_count >= this.maxRows) return deny('action_capacity_reached');
        this.read('INSERT INTO actions(id,kind,device,status,started_at,proof) VALUES(?,?,?,?,?,?)',
          req.id, req.kind, req.device, 'pending', now, req.proof ?? null);
        this.read('UPDATE state SET action_count=action_count+1 WHERE singleton=1');
        this.read('UPDATE state SET active_action=? WHERE singleton=1', req.id);
        return {granted:true, action:this.active()};
      }
      const deny = reason => ({ok:false,reason,action:active});
      if (!active || req.id !== active.id || req.kind !== active.kind) {
        // Retransmitted finish/resolve after confirmed or not_sent is harmless.
        const previous = this.read('SELECT kind,device,status,proof FROM actions WHERE id=?', req.id)[0];
        if (previous && previous.kind === req.kind && previous.status === 'uncertain' &&
          (req.op === 'resolve' ? leader : previous.device === req.device)) {
          // Late external evidence can resolve this historical row, but must
          // never mutate the newer advisory lock.
          this.read('UPDATE actions SET status=?,proof=? WHERE id=?',req.status,req.proof ?? previous.proof,req.id);
          return {ok:true,action:active};
        }
        if (previous && previous.kind === req.kind && previous.status === req.status &&
          previous.status !== 'uncertain' &&
          (req.op === 'resolve' ? leader : previous.device === req.device))
          return {ok:true,action:active};
        return deny('not_active');
      }
      if (req.op === 'finish' && active.device !== req.device) return deny('not_action_owner');
      if (req.op === 'resolve' && !leader) return deny('not_leader');
      // Opaque proof supplied by trusted clients. The server never determines
      // reset outcome and never performs a reset itself.
      this.read('UPDATE actions SET status=?,proof=? WHERE id=?', req.status, req.proof ?? active.proof, req.id);
      if (req.status !== 'uncertain')
        this.read('UPDATE state SET active_action=NULL WHERE singleton=1');
      return {ok:true,action:this.active()};
    });
  }
}
