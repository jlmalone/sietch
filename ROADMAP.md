# Sietch roadmap

Sietch already exports local SHA-256 catalogs, records IPFS file
locations, and refreshes enrolled roots through bounded observations.
The next work qualifies those workflows for a Darkmesh Suite preview.

## Preview

| Work | Evidence required |
| --- | --- |
| Release compatibility (DAR-30, DAR-31, DAR-32) | Reconcile the CLI and core versions, build from a known Sietch revision, and verify that CHOAM resolves that revision. Exercise migration and rollback on a preserved catalog copy. |
| Bounded observation (DAR-15, DAR-26) | Record initial, unchanged and small-change timings. Interrupt a scan, resume it and verify the previous complete catalog remains usable until the next publication. |
| Suite promotion (DAR-33) | Record the pinned component versions, installed artifact receipts, upgrade results and recovery procedure. |

## After preview

- Qualify paged catalog exchange after interruption, duplicate delivery
  and missed revisions (DAR-6, DAR-17).
- Demonstrate offline copy lookup on both peers. Show original observation
  time and distinguish recorded locations from currently available copies
  (DAR-23).

Sietch and CHOAM keep independent release versions. Review the
[composite-build instructions](CONTRIBUTING.md#choam-integration) when
moving CHOAM's release pin.
