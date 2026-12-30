# Filesystem and snapshot reference

[Enroll a root and run a scan](OFFLINE_CATALOG_RUNBOOK.md) before tuning
filesystem-specific behavior. Use snapshots that are already mounted
read-only. Snapshot creation, mounting and retention are operator tasks.

## Snapshot enrollment

Use a separate `rootId` for the live filesystem and for each fixed
snapshot. Reuse the ID for later snapshots only when the enrollment
explicitly selects a series.

| Mount | Fixed observation | Series |
| --- | --- | --- |
| macOS APFS | Set `snapshotUuid`. Set `mountPath` to bind a particular attachment, or omit it to resolve the mounted snapshot by UUID. Use the IDs reported for the selected mount. | Set `apfsSnapshotSeries: true` and keep the volume UUID. Update the selected `snapshotUuid` and any pinned mount path when advancing. |
| Linux Btrfs | Set `btrfsSnapshotUuid`, an absolute `mountPath`, the volume and partition IDs, and the appropriate `mountRoot`. | Set `btrfsSnapshotSourceUuid` instead of the fixed snapshot UUID. Mount a locally created read-only snapshot of that source and set `relativeRoot` to `.`. |
| Linux ZFS | Set `zfsSnapshot` to `pool/dataset@snapshot`, `zfsSnapshotGuid` to its decimal GUID as a JSON string, `relativeRoot` to `.` and an absolute `mountPath`. Omit the disk UUID fields. | Add `zfsDatasetGuid` as a decimal string. Update the selected name and snapshot GUID together. |
| Linux NILFS2 | Set `nilfsCheckpoint` to the mounted read-only checkpoint number as a decimal string, `mountRoot` to `/`, `relativeRoot` to `.`, an absolute `mountPath` and both disk IDs. | Use a new `rootId` for a different checkpoint. |

APFS, Btrfs and ZFS series accept the same selection on retry or a newer
transaction from the enrolled source. Keep the selected snapshot mounted
until validation completes. The prior catalog stays available while a
new selection validates.

Resumable final validation depends on trusted snapshot or mount identity.
Nested mounts can prevent it. An unresolved Btrfs nested subvolume stub
can also prevent publication. Exclude a subtree explicitly only when
its content is outside the agreed scan scope.

## Listing and final validation

Listing checkpoints record where enumeration stopped. Final validation
checks that the files, directory membership, ignore rules and root still
match the candidate to be published. Ordinary mutable roots require a
complete final pass within one cycle. Supported immutable roots can
resume final validation when their identity is still verified.

| Platform | Native listing checkpoints |
| --- | --- |
| macOS | APFS, and read-only NTFS, HFS+ (`hfs`) and FAT (`msdos`) when the driver positions can be confirmed. |
| Linux | On x86-64 and arm64, support includes ext4, Btrfs, exFAT, F2FS, XFS and tmpfs with usable mount identity. Eligible read-only mounts also include ZFS snapshots, NILFS2 snapshots, ISO 9660, EROFS, SquashFS, CramFS, QNX4, HFS, HFS+, ext2, FAT and NTFS3. |
| Portable fallback | Used for unsupported mounts and rejected cursors. On Linux this includes JFS, UDF, ROMFS and NFS. |

Native readers recheck page and directory evidence when reopening a
cursor. Filesystems with weaker end-of-directory signals require a
filesystem-specific completion check. On Linux, mount and boot identity
can bind reusable state, so a remount or reboot can require a new
traversal. A changed file or directory invalidates the affected work.
Unchanged sibling subtrees can remain reusable.

Portable enumeration can replay completed subtrees or resume a validated
cached listing. An uncached listing has to reach the end again. A saved
entry count alone gives no reliable position in a reopened Java directory
stream.

## Linux sealed files

On ext4, F2FS or Btrfs, set `requireVerityFiles: true` only if all included
files already use fs-verity. Sietch checks the flag, metadata and mount
identity and can retain those checks across cycles. The recorded file
digest remains its SHA-256. Apply fs-verity separately.

Use `resumeSealedFiles: true` for a mix of sealed and writable files. It
needs a unique mount ID, a readable mount table and a root without nested
mounts. The writable files, directories and ignore rules still have to
validate within one cycle.

## Listing storage

`maxListingSpoolBytes` defaults to 64 MiB and accepts up to 512 MiB.
Temporary capture and retained listings each have that allowance. The
SQLite listing cache has a separate 64 MiB limit. Lowering the spool
allowance can discard saved listings and cause re-enumeration. A listing
that exceeds the budget can fall back to streaming.

Set a longer scan window only when the needed listing or final pass can
finish within it. Bounded scans use the remaining scan time for native
enumeration. Native listings in manual scans without a cycle limit have
a 20-second timeout per listing.
