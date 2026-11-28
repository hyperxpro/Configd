# Releases

Configd follows [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html). From 1.0.0 on, the
version number tells you what an upgrade can break.

## What 1.0.0 promises

1.0.0 is a compatibility promise. It does not claim the software has no bugs. The promise covers:

- the HTTP API under `/v1`
- the driver protocol on both planes, specified in [`docs/rfc/driver-protocol/`](docs/rfc/driver-protocol/)
- every on-disk format, specified in [`docs/architecture/frozen-format-v1.md`](docs/architecture/frozen-format-v1.md)
- the public Java API of the `configd-client*` artifacts
- configuration keys and their meaning

Every format carries a version marker, and a reader refuses a version it does not know. New behaviour
arrives as a new version value, never by changing the bytes of an existing one. The full upgrade and
mixed-version contract is in [`docs/architecture/upgrade-capability.md`](docs/architecture/upgrade-capability.md).

A patch release (1.0.x) fixes bugs and changes nothing covered above. A minor release (1.x.0) can add
to the API, formats and configuration, but cannot change or remove anything already there.

## What blocks a release

A release ships with no known open bug in these classes:

1. Loss or corruption of acknowledged data.
2. A violation of a documented consistency guarantee under the documented fault model.
3. A crash or loss of availability with no workaround, in a supported configuration.
4. A security vulnerability of medium severity or higher.
5. A defect whose fix would need a change to anything the compatibility promise covers.
6. A failure of the upgrade or restore path.
7. A blocking CI job that is red without an explanation, including the nightly run.

Anything outside these classes is fixed in a patch release and listed in the release notes until it
is. That includes performance, operability gaps, cosmetic defects, and bugs with a documented
workaround. The release manager decides whether a reported bug is a blocker.

## How a release is made

**Freeze.** Once `main` is frozen for a release, only blocker fixes, documentation and
release-engineering changes go in. New features and new categories of test wait for the next minor
release. The test matrix is settled before the freeze, not during it.

**Release candidate.** `X.Y.Z-rc.1` is tagged when no blocker is open and the full CI suite,
including the nightly path, has passed three consecutive times on the candidate commit. Tagging it
runs the whole release pipeline: signed image, SBOM, provenance attestation, and a verification job
that checks all three from the published registry.

**General availability.** The final release is the same commit as the last release candidate, tagged
14 days after it. A blocker found in that window produces a new candidate containing only its fix,
and the 14 days start again.

The step-by-step commands, signing setup and rollback procedure are in
[`ops/runbooks/release.md`](ops/runbooks/release.md).

## After a release

A bug in a blocker class gets a patch release as soon as its fix is ready; it does not wait for a
schedule. Other fixes collect into the next patch release. A security fix follows
[`SECURITY.md`](SECURITY.md) for disclosure.

Each release's notes, written from [`RELEASE_NOTES_TEMPLATE.md`](RELEASE_NOTES_TEMPLATE.md), list what
changed, what was fixed, and every known open issue.
