# Optional Android ↔ Windows sync

The owner-controlled service accepts the same pairing code for multiple ChatGPT accounts. Installations using the same verified account share one room; different accounts derive separate room and encryption keys. Local SQLite remains
usable without the coordinator. The dedicated HTTPS Worker stores only
encrypted snapshots and incremental history, not ChatGPT OAuth credentials.

## Setup

Deploy the owner-only [Cloudflare coordinator](../sync-worker/README.md) on
Workers Free. Generate a random 32-byte pairing code (64 lowercase hexadecimal
characters). Its separate authentication hash is SHA-256 over the UTF-8 string
`CodexCredits sync v1 auth`, a NUL byte, and the lowercase code. Provision that
hash as the Worker's `SYNC_AUTH` secret. Never put the code or credentials in the
repository.

In Settings, enter the same HTTPS endpoint and pairing code on both devices.
Pair the device that already has the desired schedule first. Existing history can be included during pairing. Known-account records are backfilled for existing pairs; history that cannot safely be attributed to the current account is not silently uploaded.
Only upload existing local history when it belongs to the current account. A shared code grants access to the owner-controlled service; do not publish it. The code is
stored using the platform's secure credential storage. Signing out or disabling
sync stops the local pairing; rotating the Worker secret revokes its access.

## Behavior

- The desktop heartbeat is preferred while it remains available; mobile
  normally samples less often. Both keep their scheduled trigger wakes.
- Both consult fresh official quota state; a follower gives the primary a
  short grace period before taking over if the operation is not confirmed.
  If the coordinator is unavailable, each retains its original local checks.
  Duplicate five-hour requests are possible; synchronization is advisory.
- A Banked Reset attempt is pinned to one exact credit ID, ordered by expiry
  and then stable ID. Never substitute another credit if that ID disappeared.
- The primary shares the schedule plan, current quota and outcome. While
  connected, edit the shared schedule on the primary device.
- History merges incrementally by immutable record ID. A manual **更新狀態** (Update status) also drains uploaded/downloaded history pages rather than waiting for future quota polls. A bounded background continuation handles remaining records. The UI shows the observed primary device, last synchronization and backlog; an expired lease is not a live leadership claim. Locally observed quota remains authoritative. A stale peer snapshot must not regress a newer official observation.
- Android OS restrictions, sleep, network outages and API failures can delay
  steps. A successful coordinator claim is not proof of an official reset.

The coordinator uses one SQLite Durable Object per encrypted room, bounded
record retention, and no background polling or sockets on the server. See
[Workers limits](https://developers.cloudflare.com/workers/platform/limits/)
and [Durable Objects pricing](https://developers.cloudflare.com/durable-objects/platform/pricing/).
The free quotas are account-wide. No paid plan is required for a small
two-device installation. Other users should deploy their own coordinator.
