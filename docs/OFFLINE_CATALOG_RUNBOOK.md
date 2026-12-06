# Offline catalog rollout

A person at either trusted computer can search for a filename while its peer is disconnected, see all known copies of matching content, and tell when each location was last observed. This is an implementation and acceptance plan. Live coverage and performance are established during rollout.

## 1. Enroll one root per machine

Inventory mounted volumes, eligible folders, existing catalogs and their original observation dates. Record the actual machine, volume, root mapping and measurements privately. Select one representative folder on each machine. The two machines may exchange filenames and relative paths within those folders subject to exclusions. All other roots default to private. Keep historical catalogs separately identifiable with their original dates.

Assign a persistent origin and root ID, and bind the root locally to a volume identifier and relative directory. Verify a volume rename and remount resolve the same root. An ambiguous clone, missing identity or moved root requires explicit rebinding. Keep scans inside the enrolled root and volume, including around symlinks and nested mounts. Verify the existing authenticated peer connection and host key in both directions before transfer.

**Exit evidence.** Two private enrollment records, two unambiguous root resolutions, an inventory of historical coverage, and a successful read-only connection check from each end.

## 2. Publish trustworthy local observations

Sietch owns content identity, ignore handling and observation semantics. Enumerate every in-scope name. Hash newly discovered paths regardless of modification time. Reuse an existing content ID only under the documented change-indicator policy. Check identity and change indicators across hashing. Defer unstable files and retain the prior revision if the root cannot be reconciled. A cached hash retains its original byte-verification time.

Stage the full small-root inventory. Commit a revision only after enumeration succeeds throughout and the final volume and root identity checks pass. A path absent from this completed revision loses its current location. An unreadable subtree, unmounted drive or interrupted scan records a failed attempt and preserves the previous revision. Catalog operations never modify source files.

**Exit evidence.** In a local fixture discover an old-dated addition, a modification and a rename. Remove one of two copies and find the survivor. Interrupt a scan and make a subtree unreadable. Verify no false removal, and compare fixture bytes before and after maintenance.

## 3. Exchange a scoped snapshot

CHOAM exports one immutable snapshot per enrolled origin and root with a monotonic revision, observation time, format version and payload digest. Filter before serialization. Authenticate the origin and validate scope, revision, format and digest before activating staged rows in a local transaction. Preserve other origins. Duplicate delivery is harmless. Reject stale revisions and conflicting payloads at the same revision. An explicit scope withdrawal supersedes the old revision, even for the last shared root. A disconnected peer learns the withdrawal on reconnect.

**Exit evidence.** Inspect an actual fixture export for excluded names and paths. Interrupt first import and replacement, reconnect, replay old and duplicate snapshots, and withdraw the last root. Check the local index after each step. Retain the last committed view across failures and prevent stale replay from resurrecting a withdrawal.

## 4. Accept offline search on both machines

Server Monitor reads local SQLite with bounded queries. Group by content ID, expand matching groups to show known copies even under other names, and distinguish different bytes sharing a filename. Show origin, drive, path and last observed time. Label historical catalog dates, byte verification, last successful scan and last successful exchange distinctly. Show availability with its check time, including unknown or stale status.

**Pilot exit.** With the peer connection unavailable, search from each machine's Server Monitor for a known file on the other. Record both results and freshness labels privately. Reconnect and verify that a new revision converges. Keep fault injection and synthetic files in local fixtures. Use normal read-only observations of agreed files on real drives.

## 5. Bound maintenance and expand coverage

Measure initial, unchanged and small-change runs. Record directories and entries walked, bytes hashed and transferred, index rows changed and elapsed time per root. Measure a bounded read-only walk of a larger representative root before projecting cost. If enumeration dominates unchanged runs, evaluate resumable directory work or filesystem change tracking with periodic reconciliation.

CHOAM adds ordered per-origin changes for routine refresh. Commit each batch, its index updates and its cursor atomically. Duplicate batches are harmless. Recover a gap or origin reset through an authenticated scoped snapshot. Set a finite retention window from measured churn. Record successful root coverage once so unchanged files can inherit observation freshness without rewriting each row.

Route manual refresh and scheduled work through the same operation. Use the existing shared infrastructure scheduler, one active run per machine, low priority, finite runtime, I/O, transfer and retry budgets, and resumable checkpoints. Record the numerical budgets and cadence from pilot measurements before enabling recurrence.

**Rollout exit.** Demonstrate an unchanged run and small change within those budgets, incremental index work proportional to the change, clean job exit, and recovery from a missed batch. Add one agreed root at a time and repeat the checks. If a limit is exceeded or coverage becomes uncertain, pause expansion and scheduling, retain the last good catalog and resume from a validated checkpoint or snapshot. File retrieval, replication policy, quarantine and purge require separate work.
