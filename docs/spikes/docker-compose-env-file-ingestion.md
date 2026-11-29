# Docker Compose `env_file` ingestion spike (#72)

Status: design proposal for review, **not implemented**. Baseline: `main` at
`efb6e54a83207a854dcf1dfe1fb24d5007eb97ab` (29 November 2026). The published
v0.1.0 accepts `.env.example` and Compose `services.<name>.environment`; `composeServices`
is present only on unreleased `main`. A selected service with `env_file` still fails.
No product parser, DSL, output contract, or `.env.example` grammar changes in this PR.
The current `env_file` rejection and user-facing unsupported-input documentation stay in force.

## Evidence and reproducibility

- [Compose `env_file` specification](https://docs.docker.com/reference/compose-file/container-spec/#env_file): paths are relative to the Compose file; list entries are processed top-down, with the last assignment winning; inline `environment` overrides even with an empty or undefined value. Long syntax has `path`, `required` (default `true`), and `format: raw`.
- [Compose env-file syntax](https://docs.docker.com/compose/how-tos/environment-variables/variable-interpolation/#env-file-syntax): `VAR[=[VAL]]`, `=` or `:` separators, quotes, comments, interpolation and escape rules; omitted `VAL` is empty, while a missing `=VAL` is unset. These forms need distinct parsing decisions.
- Local, daemon-free `docker compose -f <fixture> config --format json` observations used Docker Compose **v2.40.2-desktop.1**. Fixtures are under [`config-contract-deployment/src/test/resources/compose/env-file-spike`](../../config-contract-deployment/src/test/resources/compose/env-file-spike); values are fabricated. `docker compose version` and CLI output were recorded during this spike, not asserted by normal offline tests.
- Pinned implementation evidence: [Docker Compose v2.40.2 `go.mod`](https://github.com/docker/compose/blob/v2.40.2/go.mod) depends on `compose-go` v2.9.0; [that version's dotenv parser](https://github.com/compose-spec/compose-go/blob/v2.9.0/dotenv/parser.go) assigns `out[key] = value`, so a later occurrence of the same key within one file wins. This is an implementation observation, not a promise about every Compose version.
- The offline [semantic spike test](../../config-contract-deployment/src/test/kotlin/io/github/inryeokoffice/configcontract/deployment/compose/ComposeEnvFileSemanticsSpikeTest.kt) asserts key/presence/provenance observations and the deliberately narrow candidate grammar. Its tiny parser discards values and is **test-only**; it is not a proposed production implementation.

`compose.yml` loads `first.env.txt`, then `second.env.txt`, then applies inline
`environment`. With no `CC_SPIKE_*` ambient variables, CLI JSON reported (the ordinary
offline test does not depend on this host condition):

| Key | Observed effective result | Implication |
| --- | --- | --- |
| `CC_SPIKE_DUP` | `third-synthetic` from second file | Last file wins. The `long.yml` probe below isolates the duplicate within the first file. |
| `CC_SPIKE_INLINE` | `inline-synthetic` | Inline overrides both files. |
| `CC_SPIKE_EMPTY`, `CC_SPIKE_EMPTY_INLINE` | Empty strings | Empty is still present. |
| `CC_SPIKE_UNSET` | `null` from inline bare entry | A Compose unset must not be counted as a provided value merely because the key occurs. |
| `CC_SPIKE_BARE` | Absent | A bare env-file entry does not supply a value without ambient lookup. |
| `CC_SPIKE_REMOVED` | `first-synthetic` | A later bare env-file entry did **not** erase an earlier assignment in this pinned CLI. The specification does not clearly settle this overlay case. |

`long.yml` succeeded when `required: false` pointed to a missing file and
reported `CC_SPIKE_DUP=second-synthetic`, confirming last-wins behavior within
the first file. `grammar.yml`
resolved `:` separators, both quote forms, and `${CC_SPIKE_HOST:-fallback-synthetic}`
to the synthetic fallback. `missing.yml` failed; Docker's own error included a
machine-specific absolute path. The prospective plugin must not copy that diagnostic.
The CLI was used only for observation; no container was started. Docker Desktop
engine was unavailable, which does not affect `config`. Host-dependent lookup,
alternate Compose versions, and `format: raw` were not experimentally validated. Normal tests must not invoke Docker.

## Baseline call path and selection boundary

`ConfigContractCheckTask` declares the explicitly configured Compose files as
`@InputFiles`, reads them under the root-project boundary, calls
`ComposeAdapter.selecting(composeServices, sources)`, and passes the adapter to
`SpringDeploymentContract.evaluate`. `ComposeParser` validates document-wide YAML and
service names, but interprets service bodies only for selected services. For a selected
body it rejects `env_file`; for an unselected body it neither rejects nor reads it.
See [task](../../config-contract-gradle-plugin/src/main/kotlin/io/github/inryeokoffice/configcontract/gradle/ConfigContractCheckTask.kt),
[adapter](../../config-contract-deployment/src/main/kotlin/io/github/inryeokoffice/configcontract/deployment/compose/ComposeAdapter.kt),
[parser](../../config-contract-deployment/src/main/kotlin/io/github/inryeokoffice/configcontract/deployment/compose/ComposeParser.kt),
[parser tests](../../config-contract-deployment/src/test/kotlin/io/github/inryeokoffice/configcontract/deployment/compose/ComposeParserTest.kt), and
[plugin selection tests](../../config-contract-gradle-plugin/src/test/kotlin/io/github/inryeokoffice/configcontract/gradle/ConfigContractPluginFunctionalTest.kt).

`SpringEnvironmentKeys.align` retains the first source for an aligned key.
`ProvidedConfiguration` contains a key and source, without a value or unset state.
Neither behavior implements Compose last-assignment precedence. Resolution must
produce the final effective Compose key and provenance **before** alignment; unset
keys must be omitted at that boundary. This is limited to Compose input and must not
silently change the existing no-`env_file` behavior, including its inline bare-key
convention. See [alignment](../../config-contract-spring/src/main/kotlin/io/github/inryeokoffice/configcontract/spring/SpringEnvironmentKeys.kt),
[model](../../config-contract-core/src/main/kotlin/io/github/inryeokoffice/configcontract/core/ProvidedConfiguration.kt), and
[ADR-0002](../decisions/0002-spring-discovery-through-spring-boot-apis.md).

## Candidate first implementation boundary

“Accept” below means the **proposed follow-up**, not current product support. A selected service currently rejects every `env_file` form. Unsupported forms
should fail explicitly with source and line, never be silently ignored or guessed.

| Construct or condition | Decision | Reason and evidence |
| --- | --- | --- |
| Scalar literal `env_file: ./a.env.txt`; list of literal paths | Accept | Both are specified; ordered fixture demonstrates list behavior. |
| Relative path anchored to the referencing Compose file | Accept | Required by Compose spec; preserve each file's own parent when several Compose files are configured. |
| Ordered files, repeated references and duplicate `KEY=` in a file | Accept | Resolve sequentially, last assignment wins and final source replaces earlier source. Duplicate and repeated-file fixtures should assert provenance; pinned `compose-go` confirms within-file last wins. |
| `KEY=plain` with key `[A-Za-z_][A-Za-z0-9_]*`, value characters `[A-Za-z0-9_./:-]*`; `KEY=`; blank lines; full-line `#` comments | Accept | Small literal, host-independent subset; empty is present. The test-only grammar probe exercises the boundary. This is deliberately narrower than Compose. |
| Inline `environment` with an explicit value, including `""` | Accept | Compose spec says inline wins. Resolve before Spring alignment; do not compare or emit values. |
| `env_file` on an unselected service | Accept (skip) | Matches #71 selected-service body boundary; document-wide validation still applies. |
| Long syntax `path`/`required: true` | Defer | Defined by spec, but the initial surface should remain literal scalar/list paths. Add after input and failure semantics are tested. |
| `required: false` and a missing file | Defer | CLI skips it, but optional file appearance/disappearance must be a tracked Gradle input. Do not approximate as always absent. |
| `format: raw` | Defer | Raw values and interpolation differ; no raw runtime probe was performed. |
| Bare env-file `KEY`, inline bare `KEY` when an env file participates | Reject | Ambient lookup and unset/overlay interaction cannot be represented by presence-only core; pinned CLI preserved an earlier file value after a later bare entry. Keep the legacy no-`env_file` inline rule unchanged. |
| `KEY: value`, quotes, inline comments, `export`, backslash escapes, interpolation (`$VAR`, `${VAR}`), unsupported key or value characters | Reject | Compose supports some forms, but interpretation may depend on quoting, environment, or escape context; synthetic grammar probe rejects these rather than reusing `.env.example` syntax. |
| Missing, unreadable, directory, unsafe path, invalid UTF-8 or malformed declaration | Reject with safe diagnostic | Fail deterministically before comparison. See path and redaction rules below. |
| Compose includes/extends, overlays, host expansion, value comparison | Defer | Explicitly outside #72's first implementation scope. |

The literal value alphabet is a *reviewable candidate*, not a compatibility claim.
In particular, it excludes whitespace, `#`, `=`, `$`, quotes and backslashes. The
follow-up can expand it only with fixture-backed grammar rules and a privacy review.
This bounded grammar is intentionally separate from `DotenvParser`: the existing
`.env.example` parser rejects duplicate keys and bare declarations, as the spike test
demonstrates. Its contract and diagnostics remain unchanged.

The Compose effective map is resolved **per selected service and Compose file** before
conversion to `ProvidedConfiguration`. The existing union of independently configured
Compose files and `.env.example` inputs remains a separate first-source operation;
this proposal does not claim that it models Compose overlay merging or precedence
between those different inputs.

## Path, I/O and data-flow contract

For each **selected** service in each configured Compose file, parse literal
`env_file` references in declaration order. Resolve a reference against that Compose
file's parent, then check that the normalized path stays under the root project.
Reject empty, absolute, drive-relative, UNC, `..` traversal and interpolated paths.
Reject symlinks in the reference path (including an in-root symlink in the first
implementation); check the real path against the real root as a second boundary.
Reject missing files, directories and unreadable files. Deduplicate only for Gradle
input tracking, not for resolution: a repeated reference still participates in order.
Report only root-relative normalized paths and line numbers. Avoid including the
underlying I/O exception as a cause if its message contains an absolute path. A
check-then-open race is possible; open and verify the same file identity where the
platform permits it, or fail closed if identity changes. The future implementation
must define a portable strategy and test it before support is claimed.

Proposed narrow flow (API names are illustrative, not added here):

```text
Gradle task inputs: Compose files + composeServices
  -> pure deployment discoverSelectedEnvFiles(ComposeSource, selection)
       returns ordered {Compose source, service, source line, literal relative path}
  -> Gradle plugin validates/resolves paths and declares each selected file as an input
       (path metadata only in configuration-cache state)
  -> Gradle task action reads UTF-8 contents under the root boundary
  -> pure deployment resolveSelectedCompose(Compose sources, supplied env-file sources)
       applies ordered file assignments, then inline overrides; drops unset keys
       and returns effective key + final relative provenance, never values
  -> existing Spring alignment and core comparison
```

The discovery and resolution API should live in `config-contract-deployment` and
take caller-supplied content, without filesystem, Gradle, or host-environment access.
Only `config-contract-gradle-plugin` may touch files or Gradle providers. No Compose
concept or value enters core. A public deployment API addition requires a separate
compatibility review and, if its shape is durable, an ADR per
[architecture](../architecture.md) and [public API policy](../public-api-policy.md).
The follow-up must preserve the current API for inputs without `env_file`.

## Gradle input and configuration-cache verification plan

The current task declares only explicitly configured inputs. Reading a referenced
file inside the task action without declaring it would leave that file out of Gradle
input fingerprints. Compose-file edits are already tracked; they can change the
reference list, but the follow-up must also update the derived input collection.
Use a configuration-time
`ValueSource` or equivalent tracked provider to discover **only selected** relative
path names from Compose content, and wire the resolved regular files to a
`@InputFiles` property with relative path sensitivity. Its returned/serialized
value must contain paths only, never file contents or parsed values. Gradle's
[configuration-cache requirements](https://docs.gradle.org/current/userguide/configuration_cache_requirements.html)
describe re-evaluation of a `ValueSource` and invalidation when its result changes;
the [configuration-cache guide](https://docs.gradle.org/current/userguide/configuration_cache.html)
confirms that task state is serialized. This
design still needs a TestKit proof using the checked-in Gradle 9.8.2 Wrapper.

Required offline TestKit matrix for the implementation PR, each case run with
`--configuration-cache` and synthetic temporary project files:

| Transition | Expected evidence |
| --- | --- |
| First run, identical second run | Second run reports configuration-cache reuse; same selected inputs and report. |
| Change only selected env-file contents | Cache may be reused for configuration, but `configContractCheck` runs with changed input fingerprint and updated result. |
| Add/remove a reference in a selected Compose service | Compose input change invalidates discovery/cache as needed; input set and result change. |
| Add/remove a file for a declared reference | Missing required file fails safely; adding it recovers; removing it fails again, even with cache reuse enabled. |
| Edit an unselected service's reference or file | No file read or secret-derived input; document-wide YAML validation still occurs. |
| Absolute/traversal/symlink escape; unreadable/directory path | Deterministic rejection, relative diagnostic only, with `--stacktrace`. |
| Repeat reference, multiple Compose files, same key across files | Ordered effective provenance; input declaration may deduplicate physical files. |

These are **planned tests**, not results of this spike. The current plugin
TestKit suite verifies configuration-cache reuse for explicit inputs and #71
selection, but does not exercise dynamically discovered env-file inputs. An
implementation PR must record the actual cache messages and task outcomes before claiming the boundary
works. Gradle's file fingerprints and configuration-cache reuse are separate: reuse
of the task graph does not mean a changed file may be treated as up-to-date.

## Redaction, alternatives and follow-up gate

The synthetic spike test asserts that a successful result contains only key,
presence and source, and that malformed input diagnostics and stacktraces omit a
distinctive value sentinel and original line. This is a boundary probe, not a
redaction guarantee for a future Gradle task or filesystem exception. The follow-up
must additionally test the **actual Gradle task** on success, parser failure, missing/unreadable file,
path rejection and `--stacktrace`, asserting no values, raw lines or machine-specific
absolute paths in stdout/stderr, reports or configuration-cache diagnostics. Use
fabricated values only. Do not attach raw I/O/parser exceptions or serialize file
contents as provider/task state. A failure should identify the relative file and
line or reference location without printing its content.

Alternatives considered: reusing `DotenvParser` conflicts with Compose duplicate
and bare semantics; accepting full Compose syntax or invoking Docker at build time
would add environment-dependent behavior; reading every env file under the project
would violate #71 selection and expose unrelated contents; resolving files only in
the task action would omit dynamic inputs. These are rejected for the first scope.

Open decisions for review: whether an even smaller value alphabet is preferable;
whether to accept safe in-root symlinks after a portable race-resistant open strategy;
whether inline bare keys with an env file should be rejected as proposed
or handled through an explicit unknown state; how to track optional missing
files if long syntax is later admitted; and whether public discovery/resolution types
need an ADR. The pinned CLI observation does not settle behavior across Compose
versions or host environments.

**Separate implementation issue completion conditions:** retain current rejection
until its PR lands; implement only the accepted rows; add a selected-service-only
pure discovery/resolution API and plugin-owned, root-bounded I/O; demonstrate every
configuration-cache matrix row with offline TestKit on the checked-in Wrapper; test
file/inline ordering, duplicate provenance, empty values and bare rejection; prove
redaction under `--stacktrace`; leave `.env.example`, no-`env_file` behavior, public
DSL and output contract stable; update usage/compatibility docs and ADR if needed;
pass targeted tests, `check`, `build` and `git diff --check`. Long syntax, raw format,
interpolation and host lookup require separate evidence and review before support.
