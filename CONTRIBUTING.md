# Contributing to Sietch

Use JDK 21 and the checked-in Gradle wrapper.

```sh
./gradlew :sietch-cli:installDist
git diff --check
```

## Project layout

| Path | Responsibility |
| --- | --- |
| [`sietch-core`](sietch-core/) | Directory walks, hashing, ignore rules, bounded observations, Kubo client, location registry and resolver. |
| [`sietch-cli`](sietch-cli/) | Command parsing and operator output. |
| [`src/main`](src/main/) | Compatibility entry points for the root Gradle tasks `index` and `inspectDb`. |

Update the [CLI reference](docs/CLI.md) when command behavior changes.
For Kotlin or build changes, run `./gradlew test`. The repository CI
runs that command under JDK 21. In the pull request, state what changed,
what consumers need to know and how you verified it.

Use synthetic files and neutral machine names in all fixtures.
[Trusted-machine context](docs/TRUSTED_MACHINE_CONTEXT.md) describes where
to keep real operational details.

## CHOAM integration

CHOAM includes a sibling `../sietch` checkout and consumes
`vision.salient.sietch:sietch-core`. Preserve its API or coordinate a
versioned change with CHOAM. CHOAM release builds require a clean Sietch
checkout at the revision recorded in CHOAM's `SIETCH_RELEASE_REVISION`.
Verify the pin before producing a CHOAM release.
