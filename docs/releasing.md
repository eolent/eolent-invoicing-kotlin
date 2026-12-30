# Releasing the artifacts

Every artifact of `invoicing/*` (seven, group `com.eolentislabs.eolent`: `eolent-invoicing-domain`, `-contracts`, `-application`, `-infrastructure`, `-api`, `eolent-invoicing`, the one an application installs, and the optional `eolent-invoicing-pdf`) is released together, with one version (hub ADR 0004 as amended by ADR 0013, lockstep per repository). The React and .NET implementations of the module are released with the same version.

**The release is the maintainers' decision.** Nothing in this repository tags, runs the release workflow or publishes on its own, and a change must not either.

## The version line

The version is the `version=` line of `gradle.properties`, and the module manifest carries the same one (`./gradlew checkManifestVersions`, part of `check`). While the major version is `0`, a version of Invoicing supports one kernel minor: `0.2.x` needs the `0.2` kernel named by `eolent-kernel` in `gradle/libs.versions.toml`; the hub's `modules/catalog.json` records the range.

## What the pipeline does

| Step | Where | What it guarantees |
|---|---|---|
| Build, tests on PostgreSQL and MySQL, licences, the contract with the .NET module | `ci.yml`, on every pull request | the code that is tagged was green |
| The tag gate | `release.yml`, job `stage` | the tag `v<version>` equals `gradle.properties` |
| The trademark gate | job `stage` | until `TRADEMARK_CLEARED` is `true`, only `X.Y.Z-alpha.N` |
| Staging | job `stage` | `publishAllPublicationsToStagingRepository` writes the publications to `build/staging-deploy` |
| The staging check | job `stage`, `tools/release/check-publication.py` | every published project and nothing else; the jar, sources jar, javadoc jar, POM and Gradle module file of each, with checksums; the POM metadata Maven Central requires; no database driver |
| SBOM | job `stage` | CycloneDX |
| Attestation | job `attest` | GitHub attests where every jar and POM was built |
| Publication | job `publish` | below |
| Against the kernel's `main` | `nightly.yml`, every night | a kernel change that would break the module shows up before the kernel releases it; never blocks a pull request, never publishes |

To rehearse, run the release workflow by hand from the Actions tab with `publish` off: nothing leaves GitHub.

## The two switches that guard publication

1. The repository variable **`PUBLISH_ENABLED`** is `true`.
2. The **`release` environment** has a required reviewer (the maintainer), who approves every publication.

Only a version tag publishes. The publish job refuses to run unless the CI workflow succeeded on the tagged commit. A published version cannot be changed or removed from Maven Central: a mistake is fixed with a new version.

## One-time setup (the maintainer, on the websites)

The group `com.eolentislabs.eolent` is inside the namespace `com.eolentislabs`, which eolent-kotlin uses already; if that namespace is verified for the same Central Portal account, steps 1 and 2 are done.

1. **The namespace.** In the [Central Portal](https://central.sonatype.com), the namespace `com.eolentislabs` verified (DNS TXT record on `eolentislabs.com`).
2. **A Portal user token.** Account, Generate User Token: its username and password become the secrets `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` of the `release` environment of this repository.
3. **A PGP key for the signatures,** published to a key server Maven Central reads; the private key and its passphrase become `MAVEN_SIGNING_KEY` and `MAVEN_SIGNING_PASSWORD` of the `release` environment.
4. **GitHub.** Settings, Environments: create `release` with the maintainer as required reviewer, and add the four secrets there, never as repository secrets.
5. Leave `PUBLISH_ENABLED` unset until steps 1 to 4 are done; then set it to `true`.

## To release

1. In a pull request: set `version=` in `gradle.properties` and the `version` of the module manifest, raise `eolent-kernel` if the release moves to a newer kernel, write the release notes in `CHANGELOG.md`. All checks green.
2. Tag the merge commit `v<version>` and push the tag. A tag that differs from the version stops the workflow.
3. Read the `stage` job: the staging check, the SBOM and the attestation.
4. With `PUBLISH_ENABLED` on, approve the `release` environment. The artifacts appear on Maven Central after the Portal's validation, and in search some time later.

## Known gaps

- The javadoc jar holds a README that points at the KDoc in the sources jar.
- The SBOM is the CycloneDX report of the whole build, not one per artifact.
