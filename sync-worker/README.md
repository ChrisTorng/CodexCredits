# Codex Credits private sync coordinator

An optional, owner-operated Cloudflare Worker plus SQLite Durable Object. It uses
one object per opaque room, with no anonymous enrollment, no external API calls,
no timers or always-connected sockets, and no access to an OpenAI account.
Clients independently read their official account and perform user-authorized
actions; this service only coordinates them.

## Provisioning

The Worker starts closed: every request fails authentication until the owner
provisions `SYNC_AUTH` as a 32-byte lowercase hexadecimal secret. Use a
cryptographically random, dedicated authentication secret or locally derive
it from high-entropy pairing material with a separate authentication context.
Never use an OpenAI OAuth credential, session cookie, email address,
account identifier, or encryption key as the Worker secret. Never commit it.

On the owner's already authorized **Workers Free** account, review
`wrangler.jsonc` and select a private deployment name. Use the official
Wrangler CLI, from this directory, with the correct account selected:

1. `npx wrangler deploy` — creates the SQLite namespace and Worker. It
   rejects every request before the secret is set.
2. `npx wrangler secret put SYNC_AUTH` — enter the owner-only derived
   secret at the interactive prompt. Do not paste it into shell arguments.
3. Configure clients with the HTTPS Worker URL and the same private pairing
   material. All history, snapshots, and action proof must be encrypted
   locally by the clients before transport; clients must derive
   an opaque room from the verified local account and pairing material.

There is no general-purpose public sync service or public signup. This is a
single-owner deployment, not a multi-tenant identity provider: all clients
holding the Worker secret are trusted. The owner can use the same private code for several ChatGPT accounts: the clients derive distinct encrypted rooms from the verified account. Unrelated users should deploy their own Worker. Rotating the Worker secret revokes old clients' access; ciphertext
remains encrypted with the separate client pairing key.

## Protocol

All requests are POST, with `Authorization: Bearer <SYNC_AUTH>` and
`Content-Type: application/json`. Both endpoints require:

- `room`: 64 lowercase hexadecimal characters, an opaque account-scoped
  identifier derived locally from account identity and pairing material.
- `device`: installation-specific random identifier, 1–64 base64url-style
  characters.
- `platform`: `desktop` or `mobile`.

No raw account identifiers or OAuth credentials belong in these messages.
Opaque ciphertext fields must be unpadded base64url. The service does not
decrypt or validate the encrypted content.

### `/v1/exchange`

Request: required `after` (last received sequence, initially 0) and
`records` (up to 100 objects with `id`: unique 64 lowercase hex characters
and `cipher`: at most 4096 characters). Client must retry unchanged logical
record IDs after interrupted transport. First accepted ID wins. Records are
append-only and ordered by server sequence.

Optional `snapshot`: `{epoch,version,cipher}` (up to 65536 ciphertext
characters). Only current elected leader can update it, with current epoch
and expected existing version (0 if none); accepted writes increment the
version. Stale/follower writes do not prevent history sync.

Reply: `{server_time,leader,is_leader,records,cursor,more,snapshot,action}`.
Leader is `{device,platform,expires_at,epoch}` and all time values are Unix
seconds. `records` contains up to 100 `{seq,id,cipher}` entries; advance
`cursor` only after local ingestion. Request further pages when `more`
is true. `action` includes `advisory_active` when present: true for a live claim;
false for the most recent unresolved historical proof in the last 15 minutes
when there is no claim. Historical proof does not block either device. This
allows cross-device confirmation without repeatedly polling indefinitely.
`snapshot` is null or `{version,cipher}`. If a snapshot was
submitted, `snapshot_accepted` indicates whether it was written.

The leader lease is 300 seconds. Desktop heartbeat every 120 seconds is
recommended. The mobile follower can sync approximately every 15 minutes
(subject to OS scheduling) and immediately before a potentially due action,
and normally lets a live desktop leader poll the official account and trigger
resets. Keep the mobile's scheduled fallback wakes enabled: after a bounded
60–120 second grace, fresh official observations may justify a local action
when the expected reset has not occurred, or when sync is offline. A mobile takeover occurs at its next
successful heartbeat after the old lease expires. A desktop preempts a mobile
leader unless an advisory action is within its 120-second grace period. Once
the grace expires, the old action becomes an uncertain historical record
and the desktop may preempt. A new leader can therefore recover without
waiting for an unavailable device or an indefinite action lock. Epoch changes on every acquisition, including
reacquisition after expiry. Mobile power-saving can delay takeover; the
Worker does not wake clients or guarantee precise Android alarm delivery.

### `/v1/action`

Request includes `op` (`begin`, `finish`, or `resolve`), an opaque unique
`id` (64 lowercase hex), and `kind` (`five` or `banked`). For
`begin`, `manual` defaults to false: only the leader may begin automatic
actions; a manual action from another paired device may acquire the same
account mutex. An optional encrypted `proof` (up to 4096 characters) can
store the before-action official observations.

The reply to begin is `{granted,reason?,action}`. A positive grant is an
advisory claim, not authorization or evidence that an external action is
necessary. Clients must independently verify official account status.
A timeout or lost reply is not a grant. IDs are single-use, even after
`not_sent`; a different ID is a distinct attempt. An advisory claim
temporarily prevents other grants for up to 120 seconds from its start.
When that grace expires, the record is retained as `uncertain` with its
proof; no action is automatically marked sent, confirmed, or not sent.
After that, another distinct action may acquire a claim. A late finish
can only update its own historical record, not clear a newer claim.

Finish (original device only) accepts `status`:
- `confirmed`: verified external action; immutable completion.
- `not_sent`: definitely no external action was sent.
- `uncertain`: request or outcome is unknown; keeps the advisory claim
  until its 120-second grace expires.

Optional encrypted `proof` replaces the existing proof; omitting it retains
the existing value. Resolve (current leader only) accepts `confirmed` or
`not_sent` and requires nonempty encrypted proof. Clients must only call it
after fresh official account evidence or explicit human decision: the
coordinator cannot validate opaque proof. Finish/resolve replies contain
`{ok,reason?,action}`. Historical records are durable tombstones; the
action endpoint's returned `action` reflects the active advisory claim, null
when clear; exchange may additionally expose recent unresolved historical proof.

This coordinator favors reliability over absolute exclusion. Both clients
retain scheduled fallback wakes; an offline client may use its local
scheduler, and a client seeing an unfulfilled reset may act after bounded
grace if current official quota/target evidence indicates it is needed.
For a banked reset, recheck the exact target ID before attempting it.
Neither this service nor a grace expiry is authorization for any external
request. Duplicate attempts may happen; no guarantee of exactly-once
execution on the external service is possible.

## Limits and free-tier footprint

SQLite unique/indexed history ID, integer sequence primary key, indexed
action ID, and singleton metadata avoid repeated full-table scans.
A room stores at most 100,000 total historical record/action rows,
including tombstones; further new entries fail explicitly rather than
deleting history or permitting previously completed action IDs again.
Existing history remains readable. A request body is capped at 512 KiB.

For one desktop checking every two minutes and one mobile every 15 minutes,
the total is 720 + 96 = 816 basic exchanges/day. One indexed state read,
at most a few additional indexed lookups, and bounded leader heartbeat
writes are used per exchange; uploads are incremental and paged. Initial
backfill is limited to 100 records/page, and clients should pace uploads
and exponential-backoff retry failures to avoid account-wide limits.
There are no logs/traces enabled by this config and no artifact upload.

Cloudflare's official [pricing](https://developers.cloudflare.com/durable-objects/platform/pricing/)
as reviewed 2026-12-25: Workers Free includes 100,000 Daily Durable Object
requests, 13,000 GB-seconds per day, 5 million rows read/day,
100,000 rows written/day, and 5 GB SQL stored data account-wide.
Limits are shared with other applications in the same account; network
or quota failures must not block the local scheduler; clients should use
fresh official observations before any fallback action.
A production deployment and live two-device verification are required to
measure actual usage and behavior.

## Test

`node --test test/*.test.mjs` (Node 22+ with `node:sqlite`). Tests exercise
real SQLite through a synchronous storage adapter and a mocked Worker
namespace; they cover atomic storage rollback, persisted advisory claims and grace expiry,
concurrent competing claims, failover, manual/automatic coordination,
duplicate IDs, cursor, stale snapshots, room isolation, and unauthenticated
requests. They do not provision Cloudflare or execute external account
actions. Verify real Worker deployment on the user's free-tier account
separately.

For an actual local Workers runtime test rather than the storage adapter,
install the official Miniflare 5 test dependency in a temporary directory
(or any existing Node development directory), then run the integration
smoke test from `sync-worker`:

```sh
npm install --prefix /tmp/codexcredits-test-runtime --no-save miniflare@5.20261217.1
MINIFLARE_MODULE=/tmp/codexcredits-test-runtime/node_modules/miniflare/dist/src/index.js node test/workerd-smoke.mjs
```

This instantiates the actual Worker and SQLite Durable Object in workerd,
using a temporary fixture secret, no Cloudflare account, no deployment.
