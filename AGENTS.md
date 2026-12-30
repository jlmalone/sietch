# Working in Sietch

Apply the machine-level instructions first. Follow
[CONTRIBUTING.md](CONTRIBUTING.md) for build commands and module boundaries.

- Preserve the public `sietch-core` APIs CHOAM uses. Coordinate and
  version any intentional breaking change.
- Run `./gradlew test` after Kotlin or build changes.
- Keep generated Gradle, Kotlin, database and catalog files untracked.
- Treat tracked text and Git history as public. Use neutral machine
  names, documentation addresses and synthetic files. Keep real
  hostnames, account names, paths, mount labels, private repo names and
  catalog or database contents out of Git.
- Read [Trusted-machine context](docs/TRUSTED_MACHINE_CONTEXT.md) before
  sharing private operator notes. Keep those notes in ignored
  `AI.local.md` and runtime databases outside the checkout. Store
  credentials separately from local overlays.
