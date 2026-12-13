# Sietch

[![CI](https://github.com/jlmalone/sietch/actions/workflows/ci.yml/badge.svg)](https://github.com/jlmalone/sietch/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

IPFS-backed universal content index. Catalogs files with content-addressed identifiers (CIDs) — same file = same CID, forever, regardless of where it lives.

## What It Does

Sietch indexes directory trees and produces catalogs with:
- **IPFS CIDs** — content-addressed identifiers computed via Kubo
- **Raw CID vectors** — deterministic CIDv1/raw/sha2-256 identifiers computed
  locally for exact protocol bytes, with fail-closed Kubo block publication and
  pin verification
- **SHA-256 hashes** — cryptographic integrity verification
- **File sizes** — space accounting
- **Location tracking** — which files live on which machines

```
path                    cid                                           sha256              size
main/kotlin/App.kt     bafkreifzbrtilt...                           b90c6685ce08...     7053
lib/Utils.kt           bafkreib2g5k5ex...                           3a3755d25cbd...     4340
```

## Why

Files spread across multiple machines (NAS, cloud, laptops) are referenced by paths — brittle, machine-specific, and break when content moves. IPFS CIDs solve this at the protocol level: content-addressed, location-independent, permanently verifiable.

Sietch is the index layer. CHOAM is the transport layer (rsync). Kubo is the IPFS node.

## Install

Requires JDK 21+.

```bash
git clone https://github.com/jlmalone/Sietch.git
cd Sietch
./gradlew build
```

## Usage

### Bounded Offline Observations

A completed traversal can stage a candidate for publication in a later
cycle. Sietch checkpoints file metadata validation against that candidate's
file index. The cursor advances only after checking the file's recorded
identity, metadata, and device. Before publishing, Sietch also rechecks
directory membership evidence, ignore rules, and the enrolled root.
Large directory sets use four low-priority validation workers under the same
scan deadline. Publication still requires every directory check to succeed.
Bounded scans read directory evidence in pages from the matching traversal
checkpoint, so pending publication files do not duplicate the directory set.
Until publication, the prior observation remains available.
If a scan stops after the atomic catalog rename, the next scan can finish
recording its summary and index from a receipt tied to the installed file.
Every bounded scan validates the staged file metadata before publication,
including unchanged scans. Snapshot-bound validation and enrolled verity
files can resume from a persisted file cursor. Ordinary mutable roots
recheck staged files and directory evidence within one cycle. The
`observe` command exits with status 75 on budget deferral. Any previous
catalog remains available.

Bounded traversal also saves completed subtrees, their file observations, and
the byte offset after each completed child in a cached directory listing.
The next cycle can continue directly in the cached listing, and a different
root or changed directory and ignore evidence invalidates saved progress.
When validation identifies a changed subtree, the next cycle clears that
subtree's pending rows in bounded batches and rewinds its ancestors.
Completed sibling subtrees remain reusable. A changed root starts a new traversal.
When final validation finds an in-place file edit, it drops that file's staged
row and rewinds the ancestors needed to revisit it.
When the cache fills, new listings can reclaim space from completed
directories and prior scans. Listings for unfinished directories stay pinned.
If a listing exceeds cache capacity, that directory still uses a streaming
walk. Native macOS listings stream the spool prefix and remaining entries
together when the spool fills. Completed child subtrees remain reusable.
If native listing capture overruns the cycle or exceeds the spool budget,
the next cycle can process entries directly from the listing stream.
When replaying an uncached listing, Sietch reuses file rows already staged
in the same traversal. Those rows go through pending publication validation.
An uncached directory still needs a complete enumeration before publication.
Java's directory stream has no durable position and does not specify entry
order. A persisted entry count therefore cannot safely skip names on reopen.
A filesystem-specific cursor would need verified reopen semantics, identity
and change checks. Final validation across cycles needs an immutable snapshot
or a reliable change generation covering the enrolled tree.
[Java DirectoryStream](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/DirectoryStream.html)
[Darwin getdirentries](https://developer.apple.com/library/archive/documentation/System/Conceptual/ManPages_iPhoneOS/man2/getdirentries.2.html)

For an enrolled root on a mounted APFS snapshot, bounded scans can checkpoint
final directory validation after each page. The mount must be read-only and
`diskutil` must report the same snapshot UUID for the mounted path. Sietch
checks named APFS data mounts as well as snapshot device nodes, and rejects
roots containing nested mounts. Sietch uses an existing mount.
[APFS snapshots](https://support.apple.com/en-ca/guide/disk-utility/dskuf82354dc/mac)

To pin one mounted macOS snapshot in `sietch observe`, give it a new
`rootId` and set `snapshotUuid` in the enrollment. Set the absolute
`mountPath` to pin the attachment location, or omit it to resolve one
already mounted snapshot by its UUID.
Use the filesystem and partition identifiers reported for that mounted
snapshot. Keep the snapshot catalog separate from the live-volume catalog.
Sietch stores the binding beside the catalog and rejects a later attempt to
reuse that root ID for a different snapshot.
For successive snapshots of one APFS volume, enroll a new `rootId` and set
`apfsSnapshotSeries` to `true`. Keep the enrolled volume UUID and update the
selected snapshot UUID when advancing. Update the mount path if it was
pinned and the attachment location changed. Sietch accepts a retry
or a newer snapshot transaction reported by `diskutil`, and keeps the previous
catalog until the selected snapshot validates.
On macOS APFS roots and Linux ext4 or Btrfs roots on x86-64 or arm64, Sietch can save the
native directory position after each completed listing page. It checks directory
change evidence around each page and verifies the preceding page on resume.
When Linux exposes a unique mount ID for ext4 or Btrfs, Sietch also binds
ordinary scans and their reusable hashes to the mount and boot.
If the cycle stops midway through a native page, Sietch retains the
completed child position. On resume it rereads that page and only skips
those children when the full page matches the checkpoint.
Sietch repeats the preceding-page check whenever it reopens a descriptor.
If a native cursor is rejected, Sietch repairs that directory subtree and
uses streaming enumeration there on retry. Writable volumes still require
the final directory evidence pass in one cycle.
When a file or directory evidence change queues a scoped repair,
`observe` exits with status 75 so maintenance retains the continuation.
Volume access failures remain separate.

When the portable reader or macOS command-line fallback finishes
capturing a large directory, Sietch can retain completed spools for
multiple directories within a shared 64 MiB limit per enrolled root by
default. Set `maxListingSpoolBytes` in the enrollment to raise each of the
temporary and retained spool allowances, up to 536870912 bytes (512 MiB).
Those two allowances can be in use together. The SQLite listing cache has
its own 64 MiB limit. If the allowance is reduced, Sietch drops excess
retained listings and re-enumerates any directory whose saved cursor lost
its listing. The capture still has to finish within a scan cycle.
New captures store basenames under the listed directory, so deep paths
consume fewer bytes. Existing absolute-path captures remain readable.
If initial capture runs out of time, the next matching traversal gives
that directory one capture attempt before it walks other directories.
Sietch checks the directory identity before and after this attempt.
The command-line retry writes directly to the private spool with a
process file-size limit. On Linux it requires `/usr/bin/find` and a
verified directory descriptor on x86-64 or arm64.
An incomplete capture returns to streaming.
Traversal can resume from the saved byte position without copying the
completed listing into SQLite. The spool is discarded if its evidence
changes or traversal finishes. A listing that cannot reach end of
directory within the capture budget still needs a resumable native reader.
[Linux getdents64](https://man7.org/linux/man-pages/man2/getdents.2.html)

If a portable listing or a live metadata pass runs out of time, a
longer bounded window can help when the entire pass fits within it.
For a local `sietch observe` run, `--max-seconds` controls that window.
For CHOAM scheduled maintenance, `continuationScanSeconds` applies to
pending scans and must fit within `totalSeconds` after reserving
`publishSeconds` and 12 seconds for scan exit. The effective scan budget
can be shorter once the cycle has started. If even the longer window
cannot complete the pass, the previous complete catalog remains current.

Linux exFAT, F2FS and XFS roots can use native listing checkpoints when the kernel provides
a unique mount ID. Sietch binds pending work and reusable hashes to that mount
and boot. After a remount, it starts a new traversal and rehashes files before
reusing their results.
[Linux statx mount IDs](https://man7.org/linux/man-pages/man2/statx.2.html)
[Linux F2FS directory iterator](https://github.com/torvalds/linux/blob/master/fs/f2fs/dir.c)

Read-only Linux ISO 9660 mounts can resume native directory paging on
x86-64 and arm64 when the mount has a unique ID. Sietch compares the
descriptor position with the directory size at end of input. An early
zero-length read stops the scan and preserves the published catalog.
The final validation pass still runs within one cycle.
[Linux ISO 9660 directory iterator](https://github.com/torvalds/linux/blob/master/fs/isofs/dir.c)

Read-only Linux EROFS mounts with a unique mount ID also support native
directory checkpoints on x86-64 and arm64. Sietch verifies the preceding
page before advancing from a saved offset. An empty read confirms the end
only at the on-disk directory size or one position later for a synthesized
dot entry. Final publication validation still runs within one cycle.
[Linux EROFS directory iterator](https://github.com/torvalds/linux/blob/master/fs/erofs/dir.c)

Read-only Linux SquashFS mounts with a unique mount ID use the same
directory checkpoint rules. Sietch checks that the final open descriptor
position equals the directory size because an I/O failure can return
zero before that boundary. Final publication validation still runs
within one cycle.
[Linux SquashFS directory iterator](https://github.com/torvalds/linux/blob/master/fs/squashfs/dir.c)

Read-only Linux CramFS mounts with a unique mount ID can resume by byte
position. An empty read counts as completion only at the exact directory
size. Final publication validation still has to complete in one cycle.
[Linux CramFS directory iterator](https://github.com/torvalds/linux/blob/v6.12/fs/cramfs/inode.c#L647)

Sietch can also resume a read-only Linux QNX4 directory on a uniquely
identified mount. A block read failure can yield an empty result before
the end, so Sietch requires the exact on-disk directory size at completion.
Linux JFS does not supply this evidence: it can return its terminal cookie
after a failed index or page read.
[Linux QNX4 directory iterator](https://github.com/torvalds/linux/blob/v6.12/fs/qnx4/dir.c#L17)
[Linux JFS directory iterator](https://github.com/torvalds/linux/blob/v6.12/fs/jfs/jfs_dtree.c#L2758)

Linux UDF and ROMFS continue to use portable listing. UDF can reread the
directory from the beginning in the kernel after reopening or seeking.
ROMFS can report an empty read after a device error, so an empty read
alone does not establish its terminal position.
[Linux UDF directory iterator](https://github.com/torvalds/linux/blob/master/fs/udf/dir.c)
[Linux ROMFS directory iterator](https://github.com/torvalds/linux/blob/master/fs/romfs/super.c)

Linux NFS also uses the fallback. Its kernel directory reader can return
an empty result after the server loses a directory cookie. The saved seek
position does not carry independent evidence of server-side completion.
[Linux NFS directory reader](https://github.com/torvalds/linux/blob/v6.12/fs/nfs/dir.c#L1275)

Read-only Linux HFS mounts with a unique mount ID support native listing
checkpoints on x86-64 and arm64. The terminal cursor must equal the held
directory's size, which the driver defines as the entry count plus the dot
entries. Final validation still needs one complete cycle.
[Linux HFS directory iterator](https://github.com/torvalds/linux/blob/master/fs/hfs/dir.c)
[Linux HFS directory inode](https://github.com/torvalds/linux/blob/master/fs/hfs/inode.c)

Read-only Linux NILFS2 mounts with a unique mount ID can resume native
directory paging on x86-64 and arm64. Sietch probes the previous kernel
page and replays the read before accepting a page-aligned offset. Final
publication validation can span cycles when the live mount reports an
explicit read-only snapshot checkpoint. To pin one, set `nilfsCheckpoint`
to its decimal string, `relativeRoot` to `.`, `mountRoot` to `/`, and
provide the absolute mount path and existing volume and partition IDs.
Use a new root ID for a different checkpoint.
[Linux NILFS2 directory iterator](https://github.com/torvalds/linux/blob/master/fs/nilfs2/dir.c)
[NILFS2 snapshot mount options](https://docs.kernel.org/filesystems/nilfs2.html#mount-options)

Linux tmpfs roots on x86-64 or arm64 use the same mount and boot
binding. A saved directory position is reusable when the cursor
advances and replay of the preceding page matches. A rejected cursor
falls back to portable enumeration. Final validation on a writable
tmpfs root still has to fit in one cycle.
[Linux tmpfs directory offsets](https://github.com/torvalds/linux/commit/a2e459555c5f9da3e619b7e47a63f98574dc75f1)

Read-only Linux ext2, FAT, HFS+ and NTFS3 mounts with unique mount IDs can also resume
native directory paging. Writable mounts of those filesystems use portable
enumeration. These cursors resume the listing. Final live validation still
has to complete in one cycle.
On Linux HFS+, an empty page confirms completion only when the held
directory cursor reaches the kernel's catalog entry count, including dot
entries and the private catalog entry when present.
[Linux ext2 directory iteration](https://github.com/torvalds/linux/blob/master/fs/ext2/dir.c)
[Linux HFS+ directory iteration](https://github.com/torvalds/linux/blob/master/fs/hfsplus/dir.c)

Resuming Btrfs snapshot validation requires a unique mount ID and boot
identity. A remount or reboot requires fresh validation of the snapshot.
Without that evidence, final validation must finish within one scan cycle.

On Linux ext4, f2fs and Btrfs, an enrollment can set
`"requireVerityFiles": true` when its included files already use
fs-verity. Sietch checks the kernel's verity flag along with the file
identity, size and unique mount ID. It can retain those file checks
across cycles on the same boot and mount. Live directory membership
and ignore rules still need a complete final pass before publication.
An included file without fs-verity prevents publication. Sietch does
not enable fs-verity or substitute its digest for the catalog SHA-256.
[Linux fs-verity documentation](https://docs.kernel.org/filesystems/fsverity.html)

For a mix of sealed and writable files on these Linux filesystems, set
`"resumeSealedFiles": true` instead. Sietch checkpoints file validation
and records the writable file positions in a private index. Before replacing
the catalog it rechecks every writable file and all live directories and
ignore rules. A unique mount ID and a readable mount table with no nested
mounts are required. The writable subset and directory checks must still
fit within one cycle.
Within the same traversal, a scoped repair invalidates the affected sealed
file proofs. Unaffected proofs can be reused when the staged catalog is
rebuilt, if the path, fingerprint, size and mount still match.

Sietch can also resume final validation on Linux when the enrolled root is the
root of a dedicated read-only ZFS snapshot mount, the kernel supplies a unique
mount ID, and no nested mounts are present. A reboot or remount invalidates
saved progress. Sietch does not create, mount, or retain snapshots itself.
On Linux x86-64 and arm64, those mounts also support native directory
paging. Sietch treats ZFS cursor values as opaque and rechecks the preceding
page before resuming.

For `sietch observe`, use a new `rootId` with `relativeRoot` set to `.`, an
absolute `mountPath`, `zfsSnapshot` set to the full `pool/dataset@snapshot`
name, and `zfsSnapshotGuid` set to the decimal GUID as a JSON string.
Omit the disk UUID fields for this enrollment. The CLI checks the GUID
against OpenZFS and stores it with the catalog so a same-name replacement
cannot take over the existing root ID.

For successive snapshots of one ZFS dataset, enroll a new `rootId` with
`zfsDatasetGuid` as a decimal string alongside the selected snapshot name
and GUID. The selection accepts a retry or a newer creation transaction
from that dataset. Keep the selected snapshot mounted until its scan
finishes. The previous catalog stays active until validation completes.

On read-only macOS NTFS mounts, native paging can use a logical directory
position after checking that it returns the same page as the driver's tagged
position. If the positions disagree, the next scan uses the streaming
fallback. Directory identity and final validation still gate publication.
[Apple NTFS directory implementation](https://raw.githubusercontent.com/apple-oss-distributions/ntfs/main/kext/ntfs_dir.c)

Sietch applies the same tagged and logical position check to read-only
macOS HFS+ mounts that report `hfs`. A changed mount or preceding page
invalidates the checkpoint. Final file validation still runs in one cycle.
[Apple HFS+ directory iterator](https://github.com/apple-oss-distributions/hfs/blob/main/core/hfs_vnops.c)

On read-only macOS FAT mounts that report `msdos`, native paging can resume
from the driver's directory position. Sietch checks the mount and preceding
page before resuming. If the cursor cannot be confirmed, it uses the portable
reader. Final validation of the live files must still complete in one cycle.
[Apple FAT directory implementation](https://github.com/apple-oss-distributions/msdosfs/blob/main/msdosfs.kextproj/msdosfs.kmodproj/msdosfs_vnops.c)

Linux can checkpoint final validation on Btrfs snapshot roots mounted read-only
without nested mounts. Before reusing earlier validation pages Sietch checks
the snapshot UUID, tree ID and generation as well as the mount and boot identity.
To pin a Btrfs snapshot, use a new `rootId` with its `btrfsSnapshotUuid`,
an absolute `mountPath` and the normal Linux volume enrollment fields.
Sietch checks the mounted snapshot before scanning and rejects replacement
with a different UUID under the same root ID.
If a Btrfs snapshot represents a nested subvolume with an empty stub,
Sietch preserves the current catalog. An explicitly ignored subtree remains
outside the scan.

For recurring observation, use a new `rootId` with
`btrfsSnapshotSourceUuid` instead of `btrfsSnapshotUuid`. Give Sietch an
already mounted, locally created read-only snapshot of that source. Keep
the snapshot mounted during its maintenance cycles. Set `relativeRoot` to
`.` to observe the full snapshot. The enrollment accepts
the same snapshot on retry or a snapshot with a newer creation transaction.
It preserves the previous catalog until the selected snapshot validates.
Sietch does not create or rotate snapshots.
[Btrfs subvolumes and snapshots](https://btrfs.readthedocs.io/en/latest/Subvolumes.html)

For `sietch observe` on Linux, set `volumeUuid` and `partitionUuid` to the UUID
and PARTUUID whose device aliases resolve to the same partition. Set
`mountPath` when more than one mount matches. For a Btrfs subvolume, set
`mountRoot` to the subvolume path reported in mountinfo. Its default is `/`.
[Linux mount information](https://man7.org/linux/man-pages/man5/proc_pid_mountinfo.5.html)

On bounded scans, native enumeration uses the remaining scan time. Manual
scans without a cycle limit use a 20-second timeout per native listing.

After traversal, Sietch assembles the candidate from ordered database pages.
It checkpoints how much of the observation and validation index is durable,
then truncates any uncommitted suffix on restart. The published JSON format
and content revision rules remain the same.

The scheduled `observe` command consumes a revision and file-count summary,
so it can commit a validated staged file without decoding all result rows.
The local summary is bound to the published file's identity. Full-result
library calls still return all rows. Successful bounded scans also retain an
indexed row cache bound to the published file. New traversals can reuse hashes
from that cache without decoding the prior catalog. An older publication or
a replaced file falls back to reading the prior JSON. Before starting a new
traversal, the scanner clears obsolete working rows in bounded batches.

File byte-verification times describe when those bytes were hashed. In-place
edits can occur after metadata checks, so transfer cleanup still requires
independent current byte verification. Final directory and ignore checks
still have to fit within a cycle.

### IPFS-Aware Indexing (New)

```bash
# Index a directory with IPFS CIDs
./gradlew :sietch-cli:run --args="index /path/to/scan --machine my-machine --ipfs http://localhost:5001"

# Resolve a CID to a file
./gradlew :sietch-cli:run --args="resolve bafkrei..."

# List content on a machine
./gradlew :sietch-cli:run --args="list --machine my-machine"

# Verify locations still exist
./gradlew :sietch-cli:run --args="verify --machine my-machine"

# Check IPFS + registry status
./gradlew :sietch-cli:run --args="status --ipfs http://localhost:5001"
```

### Classic Indexing

```bash
# SHA-256 catalog (backward compatible)
./gradlew run --args="/path/to/directory --output catalog.txt --hash sha256"

# Via Gradle task
./gradlew index -PscanPath=/path/to/directory -Poutput=catalog.txt

# Inspect a SQLite database
./gradlew inspectDb -Pdb=/path/to/database.sqlite
```

## Architecture

```
sietch-core (library)          sietch-cli (commands)
├── walkTree()                 ├── index (IPFS CIDs + registry)
├── computeHash()              ├── resolve (CID → file)
├── indexDirectory()           ├── list (machine inventory)
├── IpfsClient                 ├── verify (check locations)
├── ContentLocationRegistry    ├── catalog (legacy format)
└── ContentResolver            └── status (IPFS + registry)
```

- **sietch-core**: Pure library, no CLI deps. Used by CHOAM and other projects.
- **sietch-cli**: Clikt commands wrapping sietch-core.
- **Kubo**: IPFS reference node (default: localhost:5001, configure with `--ipfs` flag).

## Tech Stack

- Kotlin 2.0 / JVM 21
- Ktor 3.0.3 (HTTP client for Kubo API)
- SQLite JDBC (location registry + Naib)
- Clikt (CLI framework)
- Kubo 0.39.0 (IPFS node)
- Gradle 8.11

## Name

Named after the Fremen cave dwellings in Frank Herbert's *Dune*. A sietch stores water — the most precious resource on Arrakis. This tool indexes your data — the most precious resource on your drives.

## License

MIT License. See [LICENSE](LICENSE) for details.
