# Sietch

Sietch makes an inventory of files by their content. Use it to record the
SHA-256 hashes of a directory, refresh an inventory of a drive over time,
or look up files by IPFS content identifier (CID).

## Make a file catalog

Install JDK 21. From a shell with Git available:

```sh
git clone https://github.com/jlmalone/sietch.git
cd sietch
./gradlew :sietch-cli:installDist
sietch_bin="$PWD/sietch-cli/build/install/sietch-cli/bin/sietch-cli"
sietch() { "$sietch_bin" "$@"; }

demo=$(mktemp -d)
mkdir "$demo/files"
printf 'Hello, Sietch\n' > "$demo/files/hello.txt"
sietch catalog "$demo/files" --output "$demo/catalog.tsv"
cat "$demo/catalog.tsv"
```

The catalog has one row per file, with a path, a SHA-256 digest and a byte
count. Its header records the scan root, date and hash algorithm. The
example uses local files and needs no IPFS node. Keep real catalogs
private. They contain file paths.

## Choose a workflow

| If you need to | Use |
| --- | --- |
| Export a one-time list of paths, hashes and sizes | [`catalog`](docs/CLI.md#catalog) |
| Keep a refreshable inventory of an enrolled drive or snapshot | [`observe` and the offline catalog runbook](docs/OFFLINE_CATALOG_RUNBOOK.md) |
| Record IPFS CIDs and known file locations | [`index`](docs/CLI.md#index) |
| Store file bytes on an IPFS node or retrieve them later | [`pin`, `fetch` and `pull`](docs/CLI.md#store-and-retrieve-content) |

`catalog` writes a text inventory. `observe` publishes a local JSON
observation and retains the last complete version if a refresh is
interrupted. The IPFS commands use Kubo and a separate SQLite location
registry. Keep these files distinct when scripting or backing them up.

Sietch supplies the indexing library and CLI. CHOAM uses the library for
transfer workflows and handles catalog exchange. Kubo computes file CIDs
and serves stored content.

## Project links

- [Command reference](docs/CLI.md)
- [Offline catalog runbook](docs/OFFLINE_CATALOG_RUNBOOK.md)
- [Filesystem and snapshot reference](docs/FILESYSTEMS.md)
- [Contributing](CONTRIBUTING.md)
- [Roadmap](ROADMAP.md)
- [Security](SECURITY.md)
- [MIT license](LICENSE)
