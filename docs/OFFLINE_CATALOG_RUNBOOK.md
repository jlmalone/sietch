# Offline catalog runbook

Use `observe` when you need a persistent inventory of a particular drive
or mounted snapshot. Sietch publishes that inventory locally. CHOAM
handles exchange between approved peers.

## Enroll a root

Choose the directory to include and a private directory outside it for
the enrollment JSON and scan state. Generate one UUID for the machine
(`originId`) and one for the directory enrollment (`rootId`). Save both
and reuse them on subsequent scans.

Example for an ordinary Linux volume. Replace the illustrative identifiers
and mount with values from the actual machine. Linux `volumeUuid` is its
filesystem UUID and `partitionUuid` is its PARTUUID. Both aliases must
resolve to the same device. Use `lsblk -o NAME,UUID,PARTUUID,MOUNTPOINTS`
to identify them. On macOS use the volume and partition identifiers from
`diskutil info` for the selected mount.

```json
{
  "format": 1,
  "originId": "2422f268-dc4e-4a21-b620-ae8c498da381",
  "rootId": "9dfd8751-4955-4ccf-af67-dbb8d101fb20",
  "volumeUuid": "0baeca2a-c5bc-4d07-9684-a965f8058378",
  "partitionUuid": "a50c04c6-1094-4521-9c90-9c2badae022a",
  "mountPath": "/mnt/archive",
  "relativeRoot": "photos"
}
```

Set `relativeRoot` to `.` to scan the whole mount. An explicit
`mountPath` selects a particular attachment when multiple mounts match.
On Linux, `mountRoot` defaults to `/`. For a mounted Btrfs subvolume,
use its root field from mountinfo. See [filesystem and snapshot
options](FILESYSTEMS.md) for immutable roots and snapshot series.

Review exclusions before scanning or sharing. The output can contain
filenames, paths and fingerprints. Keep the enrollment, state and output
outside Git and outside the scanned root.

## Refresh the inventory

```sh
sietch observe ./private-state/photos.json \
  --max-seconds 120 --max-entries 20000 --max-hash-bytes 2147483648
```

These flags show the default budgets. Sietch writes state under the
enrollment file's parent in a directory named for `rootId`. The complete
catalog is `observation.json` inside that directory. A completed run prints
the committed revision and file count. Scan counters go to standard error.

| Outcome | Action |
| --- | --- |
| Committed revision | Read the complete observation from the state directory. |
| Exit 75 | Run the same enrollment again in the next scan window. Keep the pending state and any previous catalog. |
| Exit 77 | Restore access to the enrollment, drive or state directory before retrying. |
| Root missing, ambiguous or changed | Check mount and volume identity. Correct the mapping before retrying. |

Integrations that set `SIETCH_CLASSIFY_DEFERRALS=1` can also receive exit
79 for a time-limited deferral. If a writable root repeatedly defers
during final validation, use a longer window that can cover that pass,
narrow the enrolled scope, or use a supported read-only snapshot.

A revision replaces the previous catalog after traversal and validation
complete. Missing paths then disappear from the newest view. Cached
digests retain the time their bytes were last hashed. For a file move or
deletion, independently verify the current source and destination bytes.

## Review before enabling exchange

1. On an agreed test root, add, modify, rename and remove sample files.
   Confirm a completed scan represents each change.
2. Interrupt one scan and confirm the previous catalog is still readable.
   Resume with the same enrollment and verify the next complete result.
3. In CHOAM, scope export to approved roots and exclusions. Check both
   peers can query their last imported view offline and converge after
   reconnecting. Distinguish last observed, last exchanged and last
   verified from current availability.
4. Measure the first scan, an unchanged scan and a small update before
   scheduling it. Use one bounded maintenance run per host and keep the
   prior revision available for recovery.

For CHOAM maintenance, `continuationScanSeconds` has to fit under
`totalSeconds` after reserving `publishSeconds` and 12 seconds for scan
exit. Work earlier in the cycle can reduce the effective scan window.

### Exchange acceptance

Use these checks before relying on a peer's catalog for offline lookup.

- Filter before exporting. Import only an authenticated snapshot from
  the enrolled origin and root, with a supported format and matching
  digest. Activate the replacement only after validation completes.
- Try an interrupted import, stale and duplicate revisions, and an
  explicit withdrawal of the last shared root. Check that the last
  committed view survives interruption and stale replay cannot restore
  withdrawn locations.
- Search by filename from both peers while disconnected. Check that a
  result can show known copies under different names, and that files
  sharing a name but containing different bytes remain distinct.
- For incremental exchange, exercise an interrupted batch and a
  cursor gap. Recover through an authenticated scoped snapshot. Commit
  the imported rows and cursor together, and set retention based on
  measured update volume.
