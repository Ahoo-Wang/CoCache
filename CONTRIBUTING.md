# Contributing to CoCache

Thanks for helping improve CoCache. This file is the contribution process. Read
[`docs/architecture.md`](docs/architecture.md) before you change coherence, storage, codec, proxy, or
Spring wiring code. It is the normative design and lists the invariants that every change must keep.
[`AGENTS.md`](AGENTS.md) collects the build commands and the testing and style rules.

## Requirements and issues

- Every change starts from an issue. Use the **Bug Report** or **Feature Request** form, or
  **A skill is wrong** for an installed agent skill. A feature request must state its acceptance criteria.
- Report security vulnerabilities privately. See [SECURITY.md](SECURITY.md).

## Branching model

- `main` is the active 8.x branch ([RFC 0005](docs/rfc/0005-v8-target-architecture.md)). Defect fixes
  for 6.x go to the `6.x` maintenance branch, cut from `v6.10.0`, and 6.10.x patch releases are cut
  from it; forward-port a fix to `main` when it still applies there. The public wiki deploys from `main`.
- `main` and `6.x` are protected. Changes land only through pull requests that pass every required check.
- Work on a short-lived branch from `main` (v8) or `6.x` (6.x fixes), named `<type>/<short-description>`, for example
  `fix/stale-l2-fill` or `feat/cluster-codec`. `<type>` is a Conventional Commits type (`feat`, `fix`,
  `perf`, `refactor`, `docs`, `test`, `build`, `ci`, `chore`). The PR labeler uses it to label the PR,
  and the labels drive the release notes.
- Pull requests are **squash-merged**. The PR title becomes the commit message, so it must follow
  [Conventional Commits](https://www.conventionalcommits.org/). Mark breaking changes with `!`, as in
  `refactor!: ...`.

## Code review

- `CODEOWNERS` requests a maintainer review on every PR.
- Reviewers check correctness first, especially concurrency and coherence invariants. Then they check
  tests, documentation, and API compatibility.

## Quality gates

`./gradlew check` must pass before you push. The `CI` workflow (`.github/workflows/ci.yml`) enforces the same gates, and `actionlint` checks workflow changes:

| Gate | Tooling | Where |
|------|---------|-------|
| Coding conventions and static analysis | Detekt + detekt-formatting (`config/detekt/detekt.yml`; `autoCorrect = false` on CI, `true` locally). Findings are uploaded to GitHub code scanning | CI · Static Analysis |
| License headers | `checkLicenseHeader` (Apache-2.0 header in every source file and build script) | CI · Static Analysis, `check` |
| Unit tests | JUnit 6, MockK, fluent-assert, shared TCK specs in `cocache-test` (`BackendProtocolSpec`, `EngineSpec`, `SetEngineSpec`, `MultiNodeSpec`, `FaultSpec`, `VersionedSpec`), each declaring `expectedCapabilities`; the async and suspending variants rerun them through `CacheAccess` | CI · Test & Coverage |
| Integration tests | Real Redis service container (`redis:8-alpine`; `cocache-redis`, `cocache-spring-boot-starter`) | CI · Test & Coverage |
| Runtime compatibility | Artifacts compile for JDK 21; the full suite also runs on JDK 25 (`-PtestJavaVersion=25`) | CI · Test (JDK 25) |
| Spring Boot baseline | Artifacts compile against Spring Boot 4.2.0 (`gradle/libs.versions.toml`) with the `kotlinx-coroutines` 1.10.2 floor; the `cocache-core`, `cocache-redis`, starter, and example tests also run with the test runtime classpath forced to Spring Boot 4.0.x dependencies (Lettuce 6.8, Spring Data Redis 4.0; `-PtestSpringBootVersion=4.0.10`) | CI · Test (Spring Boot 4.0) |
| Redis Cluster | The `cocache-redis` and starter tests also run on a 3-master, 3-replica Redis Cluster (`.github/scripts/start-redis-cluster.sh`) | CI · Test (Redis Cluster) |
| Valkey | The `cocache-redis` and starter tests also run on standalone Valkey (`valkey/valkey:9-alpine`) | CI · Test (Valkey) |
| Coverage | JaCoCo aggregate gate (lines ≥ 95%, branches ≥ 90%; TCK specs excluded) and Codecov status (project ≥ 95%, patch ≥ 85%) | CI · Test & Coverage |
| Single-node model check (non-blocking) | Lincheck model checks of the flight layer, L2, and stamps (`./gradlew :cocache-core:lincheck`). Not a required check, but a failure must be explained | CI · Lincheck |
| Protocol model (non-blocking) | TLA+ model of the coherence protocol, checked with TLC (`scripts/tlc.sh`; see [`docs/spec/README.md`](docs/spec/README.md)). Not a required check, but a failure must be explained | CI · TLC |
| Agent skills & wiki | `skills/` structure and eval suite (`python3 -S scripts/validate_cocache_skills.py`, `python3 -S -m unittest scripts.test_validate_cocache_skills`); VitePress dead-link & Mermaid checks in `wiki/` | Skills / Wiki workflows |
| Performance (on demand) | JMH `CoCacheBenchmark` compared against the base with `scripts/jmh-compare.sh -b <benchmarks> -t 1,8` (one benchmark at a time, at least five alternating rounds, same-round ratios, load gate; see `docs/architecture.md` §14); paste its table into the PR | Run locally when touching the hit path |

Integration tests need Redis at `localhost:6379`:

```bash
docker run -d --name cocache-redis -p 6379:6379 redis:7-alpine
./gradlew check
```

Every fixed defect gets a reproducing test. Orchestrate races with latches, never with sleeps.

## Documentation

Update the docs in the same PR as the change they describe:

| Change | Update |
|--------|--------|
| Coherence, storage, codec, proxy, or Spring wiring behavior | [`docs/architecture.md`](docs/architecture.md) |
| Anything a user can see: API, defaults, configuration, behavior | the wiki page under `wiki/guide/`, `wiki/operations/`, or `wiki/architecture/`, **in both `wiki/` and `wiki/zh/`** |
| Breaking change | the migration table in `wiki/guide/changelog.md` (en + zh) |

See [`wiki/AGENTS.md`](wiki/AGENTS.md) for the wiki conventions. `pnpm build` in `wiki/` is the dead-link check.

## Versioning and releases

- CoCache follows [Semantic Versioning](https://semver.org/). Breaking API or behavior changes bump
  MAJOR. Backward-compatible features bump MINOR. Fixes bump PATCH. The Redis wire format changes only
  in a MAJOR version.
- `version` in `gradle.properties` is the latest released version. The release PR changes it (see below).
- Pre-releases (`X.Y.Z-alpha.N`, `-beta.N`, `-rc.N`) carry no compatibility promise. Anything the promise below covers, the wire format included, may change between pre-releases and up to `X.Y.Z`. Publish them as GitHub pre-releases.
- The baseline is JDK 21 (8.x; the `6.x` branch stays on JDK 17), Kotlin metadata and API version 2.2 (`kotlin-stdlib` 2.2.21, `kotlinx-coroutines` 1.10.2 floor; compiled with Kotlin 2.5.0), and Spring Boot 4.x (4.0 is the oldest
  minor that CI tests). Raising any of them is a MAJOR change.
- What the compatibility promise covers:
  - Covered: `cocache-api` (user API and SPI), the public types of `cocache-core` (including
    `CoCacheFactory` and `CacheLayers`, and `JoinCacheProxies`, which the docs recommend for non-Spring join
    caches), `cocache-redis`,
    `cocache-codec-jackson` and `cocache-spring`, the published TCK in `cocache-test`
    (`BackendProtocolSpec`, `EngineSpec`, `SetEngineSpec`, `MultiNodeSpec`, `FaultSpec`, `VersionedSpec`,
    `L1Capability`, `CommandCancellation`, `CacheAccess`, `HookedBackend`, `Concurrency`, `Suspending`), the
    annotations and `CoCacheProperties` keys of the starter, metric names, endpoint paths and the wire
    format. Sealed types (`Lookup`, `L1Read`, `L1Fill`, `Envelope`) gain subtypes only in a MAJOR version.
  - Not covered: auto-configuration classes and other starter wiring (`CacheAssembler`,
    `AnnotatedCacheFactory`, bean methods), `CacheProxies` (used by the starter),
    and the generated `copy` / `componentN` functions of configuration data classes (policies,
    `RedisBackendOptions`, `KeyInspection`, properties), which may gain properties in a MINOR version.
    Construct policy types with their builders, or recompile when you upgrade to a new MINOR version.
- To release:
  1. Open a PR titled `chore(release): bump version to X.Y.Z`. It sets `version=` in
     `gradle.properties`, adds the release to `wiki/guide/changelog.md` (en + zh, with a migration
     table for MAJOR versions), and updates the version in `wiki/guide/quick-start.md` (en + zh) and
     `README.md`, plus the nav label in `wiki/.vitepress/config/{en,zh}.ts` for MINOR and MAJOR
     releases. Leave historical changelog entries untouched.
  2. After it merges, publish a GitHub Release tagged `vX.Y.Z`.

  The `Packages Deploy` workflow re-runs `clean check` and publishes to Maven Central and GitHub
  Packages. Release notes are grouped by PR labels (`.github/release.yml`). The wiki deploys to
  GitHub Pages on every push to `main`.

## Licensing

CoCache is licensed under the [Apache License 2.0](LICENSE). By contributing, you agree that your
contributions are licensed under the same terms. Every source file carries the Apache-2.0 header, and
`checkLicenseHeader` enforces it.
