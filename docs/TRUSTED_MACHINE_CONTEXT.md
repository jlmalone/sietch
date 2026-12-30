# Trusted-machine context

Keep real deployment details out of Git. Use ignored `AI.local.md` for
machine-specific notes, and keep catalogs, enrollment files and SQLite
registries with the private runtime data. Store credentials in the
operator's credential store.

The public repository and its history must use synthetic examples:
generic hostnames, documentation addresses and neutral paths. Review
logs and catalog excerpts for filenames and machine identifiers before
sharing them.

Share individual notes only when the operator authorizes a transfer to
another machine they control. Use an authenticated, encrypted connection,
review existing destination notes before replacing them, and restrict
access to the resulting file. Move catalogs or registries through the
approved data-transfer workflow rather than bundling them with notes.
