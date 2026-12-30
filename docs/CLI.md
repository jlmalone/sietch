# Command reference

[Install the CLI](../README.md#make-a-file-catalog), then run
`sietch COMMAND --help` for the flags supported by your build.

## Catalog

```sh
sietch catalog ./photos --output ./photos.tsv
```

Use `--hash sha256` for integrity checks. The other accepted values are
`md5` for legacy compatibility and `none` for a path-and-size inventory.
Without `--output`, Sietch writes a dated text file in the working directory.

`catalog` and `index` apply `~/.sietch/ignore` and per-directory
`.sietchignore` rules. Use `--no-sietchignore` only after reviewing the
expanded scan scope. Store output outside the directory being scanned.
For repeatable publication with mount identity and final validation, use
[the offline catalog runbook](OFFLINE_CATALOG_RUNBOOK.md).

## Index

Start a trusted Kubo node before running the IPFS commands. Set `--ipfs`
to its API endpoint. The CLI derives the gateway endpoint by replacing
port 5001 with 8080 if that port appears in the API URL.

```sh
sietch index ./photos --machine workstation --ipfs http://127.0.0.1:5001 \
  --db ./locations.sqlite --output ./photos.cid.tsv
```

`index` sends file bytes to the selected Kubo API in hash-only mode and
registers the resulting CIDs and file locations in SQLite. The optional
output is a CID catalog. Use `pin` when the node must retain the bytes.
Keep the Kubo API on loopback or a trusted private interface.

## Look up locations

Use the same `--db` value across commands. If omitted, it defaults to
`sietch_registry.db` in the working directory.

| Command | Result |
| --- | --- |
| `status [--ipfs URL]` | Registry counts and, with an API URL, Kubo status. |
| `list --machine workstation` | Registered CIDs, paths, sizes and verification times. |
| `verify --machine workstation` | Checks path existence and readability from this machine and updates location timestamps. Use a separate digest check for byte integrity. |
| `resolve CID --machine workstation` | Looks for a readable local copy and reports known locations. Supply `--ipfs URL` to allow a gateway result. |

A recorded location may be stale. Keep the database private because it
contains machine labels and file paths.

## Store and retrieve content

```sh
sietch pin ./photos/cover.jpg --machine workstation \
  --ipfs http://127.0.0.1:5001 --db ./locations.sqlite

# Replace CID with the identifier printed by pin.
sietch fetch CID --output ./downloaded-cover.jpg \
  --ipfs http://127.0.0.1:5001 --db ./locations.sqlite

sietch pull ./photos.cid.tsv --output ./restored-photos \
  --machine workstation --ipfs http://127.0.0.1:5001 --db ./locations.sqlite
```

`pin` uploads a file, or individual files from a directory, and pins the
content on the selected node. Confirm that the node can retain the bytes
and that its network exposure suits the files. `fetch` writes to the
specified path and registers the downloaded copy. Pick a fresh path to
preserve any existing file.

Use `pull` with a trusted CID catalog and a new output directory. It
reconstructs file paths from the catalog and prints fetched, skipped and
failed counts. An existing file of the recorded size counts as skipped.
Check the results and verify restored bytes independently before using the
output as a backup or removing an original.

## File placement and value

Use an owner-controlled registry. A SHA-256 identifies one exact file version across paths and drives.
Changing its location leaves its value intact. A new edit gets a new identity.

```sh
sietch policy --db registry.db --sha256 "$SHA256" --tier cold --value precious
sietch policy --db registry.db --sha256 "$SHA256" --tier hot
sietch policy --db registry.db --sha256 "$SHA256"
sietch policy-export --db registry.db --catalog old.txt --output annotated.txt
```

Omit either field to preserve it. INHERIT uses the drive default. HOT, WARM and COLD
express preferred placement. UNRATED, REPLACEABLE, IMPORTANT and PRECIOUS describe loss impact.
The additive file_policy_v1 table survives location removal. Neither a rating nor a catalog
entry proves availability or creates a replica. No migration assigns importance by filename.

Standard and CID text catalogs append tier and value after size. Older rows default to
INHERIT and UNRATED. CID indexing looks up the registry during export. Use policy-export to
refresh existing catalogs offline. It streams a new file, preserves unknown hashes and existing
ratings when no registry override exists, and never imports external labels into the owner DB.
Only use the output after successful exit. Keep the original for older strict consumers.
