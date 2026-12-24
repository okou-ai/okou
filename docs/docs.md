# Engineering Documentation Guide and Index

`docs/` contains reusable engineering standards, framework guidance, and shared
infrastructure contracts. Read the guidance relevant to the changed surface;
this index does not replace its detailed rules.

## Project Boundaries

- Keep HTTP handlers in `turbo/apps/api/src/signals/routes/`. Browser clients
  call the canonical API. Route same-origin webhook and OAuth paths through
  deployment configuration without introducing frontend handlers or proxies.
- Check [deployment compatibility](deployment-compatibility.md) before changing
  shared boundaries. Preserve permission checks, resource cleanup and recovery.
  Follow [code quality](bad-smell.md) for type safety and external references.
- Write repository content, comments, commits, issues and PRs in English.
  Use the user's preferred language in conversation.
- Follow [project verification](testing.md#project-verification) for changes
  and [review guidance](../REVIEW.md) for pull requests.

## Documentation Boundary

Keep reusable engineering principles, current framework architecture, shared
infrastructure contracts, and development practices here. Code quality,
React/ccstate, styling, testing, database policy, and deployment compatibility
belong in this directory when they guide future changes beyond one feature or
implementation task.

### Content That Belongs Elsewhere

| Do not store in `docs/`                                      | Examples                                                                                                                                                               | Authoritative home                                                                                                        |
| ------------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------- |
| Business-feature implementation descriptions                 | Product-option mappings, feature-specific state machines, field/endpoint inventories, UI feature catalogs, and prose that repeats code branches                        | Self-explanatory source, types, contracts, schemas, and behavior tests; task-specific decisions in the owning issue or PR |
| Implementation plans and progress records                    | Issue plans, migration steps for a particular change, batch manifests, worker handoffs, completed/remaining work, and future lint implementation plans                 | The owning GitHub issue or PR; executable migrations and scripts in their owning locations                                |
| Rollout, acceptance, and incident records                    | Per-feature release/version matrices, enablement progress, environment-specific CI or production receipts, task-specific acceptance checklists, and incident timelines | The owning issue or PR, with links to the supporting evidence                                                             |
| One-off investigations and measurement snapshots             | A single profiling trace, benchmark result, audit inventory, or diagnostic snapshot, including its CSV, JSON, image, or other attachments                              | Evidence attached or linked to the owning issue or PR                                                                     |
| Completed implementation retrospectives and retired behavior | How an old stylesheet was replaced, a finished migration narrative, retired producer details, and historical feature inventories                                       | Git history; use a clearly labeled link to a fixed revision when a remaining reference needs historical evidence          |
| Component-local setup and operations manuals                 | Installation, local configuration, and component-specific operating instructions                                                                                       | A README or operations guide next to the owning component                                                                 |

This boundary applies to every file and subdirectory under `docs/`. Moving a
task record into `docs/implementation/`, `docs/archive/`, or an attachments
directory does not make it an engineering standard. An existing task record is
not precedent for adding another one.

### Preserve Reusable Guidance

- Keep current architectural boundaries, protocol invariants, security and
  permission constraints, lifecycle ownership, and compatibility obligations.
  A shared contract can be concrete without becoming a business-feature record.
- Keep explanatory code examples, reusable verification procedures, and
  repeatable profiling or troubleshooting methods. Separate those methods from
  the measurements and acceptance results of a particular run.
- When a document mixes a reusable rule with implementation history, retain the
  rule in its owning guide and remove the task narrative. Update the existing
  topic instead of creating a document for each issue, batch, or increment.
- Historical documents remain recoverable in Git history. Removing their prose
  does not authorize removing runtime compatibility, executable rollback floors,
  security or permission checks, data, tests, or published migration history.
  Historical receipts are not proof of current deployment or acceptance state.
- When consolidating or moving guidance, preserve the rules and reusable examples
  that still apply, and update the index and actual consumers. Check relative
  links and anchors, agent and review instructions, source comments, generated
  lint-documentation URLs, and test expectations that contain the old paths.

## Directory Ownership

- `docs/`: cross-surface standards, Chat design, React development, and shared testing.
- `docs/app/`: browser application behavior, React/ccstate, styling,
  and application testing.
- `mobile/design/`: unified iOS and Android product design specification
  (principles, shared UX rules, feature contracts, and platform-only specs;
  remaining Android chapters in `android/design/` migrate here incrementally).
- `docs/ios/`: native iOS development, ccstate, design, testing, and verification.
- `docs/android/`: native Android development, state ownership, and testing.
- `docs/desktop/`: native Desktop application behavior, testing, and release contracts.
- `docs/api/`: server-side ccstate, performance diagnosis, database policy and
  lint, and API testing.
- `docs/runner/`: host/guest infrastructure, MITM addon contracts, and native
  Rust/addon testing.
- `docs/cli/`: CLI command testing and deployed CLI/product E2E guidance.
- `docs/reviews/`: [keyword review prompts](#keyword-review-prompts), one per file.

Classify by the guidance's actual owner, not its implementation language or
current filename. The CLI E2E guide also covers journeys spanning App, API, and
Runner; its CLI location does not make those tests Runner-only. Shared testing
rules live in `docs/testing.md`; surface-specific test guides live with their
owning surface.

## Keyword Review Prompts

Each file in `docs/reviews/` asks a reviewer to look closely at one pattern.
[Review guidance](../REVIEW.md#answer-the-keyword-prompts) runs
`scripts/review-prompts.mjs`, which greps the lines a PR adds and returns the
prompts that match. Frontmatter declares when a prompt applies:

```markdown
---
title: onRef
paths:
  - turbo/apps/platform/src
keywords:
  - \bonRef\(
---

What to check, what to accept, and a link to the owning guide.
```

- `paths` are Git pathspecs from the repository root. `keywords` are JavaScript
  regular expressions tested against each added line; any one of them is enough.
- Prefer a lint rule when a fast, syntax-only check can decide the case. Add a
  prompt when the pattern is easy to find but needs judgment.
- State the rule in its owning guide and keep the prompt to the questions a
  reviewer must answer. Every match costs review time, so try a new keyword
  against recent commits first: `node scripts/review-prompts.mjs <base> <head>`.

## Shared Standards and Testing

- [Bad code smells](bad-smell.md): production-code quality boundaries, including
  [external reference authority](bad-smell.md#externally-managed-references).
- [Zod imports](zod-imports.md): explicit named schema and type imports, aliases,
  top-level string formats, and bundle-measurement boundaries.
- [Fallbacks](fallback.md): legitimate exceptions, declarations, and removal gates.
- [Deployment compatibility](deployment-compatibility.md): independent releases,
  [feature switches](deployment-compatibility.md#feature-switches), persisted
  state, schema transitions, drain, and rollback requirements.
- [Credential trust boundary](credential-trust-boundary.md): sandbox-visible
  token authority, trusted-host credentials and HTTP-time resolution.
- [Node tunnel protocol](node-tunnel-protocol.md): wire contract between Okou Node
  and its clients for iroh connections, QUIC streams, browser loopback,
  sessions, tickets, targets, and services.
- [Testing](testing.md): strategy, [external behavior](testing.md#external-behavior),
  [shared patterns](testing.md#shared-patterns), [anti-patterns](testing.md#anti-patterns),
  and routes to each affected surface.
- [GitHub scripts](github-scripts.md): CI-tool ownership, command and helper
  contracts, resource handling, meaningful tests, and focused verification.
- [Chat design](chat.md): event history, optimistic streaming, action links,
  card registration, lifecycle ownership, and stable transcript layout.
- [React development](react.md): render purity, effects and commands, signal
  ownership, cache and resource lifetimes, subscription design, and performance
  measurement.

## CLI

- [CLI testing](cli/cli-testing.md): [command contract](cli/cli-testing.md#command-contract),
  parsing, external mocks, and real files.
- [CLI and product E2E](cli/cli-e2e-testing.md): deployed product journeys and Runner
  E2E boundaries.

## App

- [Platform ccstate](app/platform-ccstate.md): transport, lifecycle, module state,
  [command scheduling](app/platform-ccstate.md#debounced-and-throttled-commands),
  and import boundaries.
- [tapError](app/signals/tapError.md): error-swallowing misuse, fail-fast and
  loadable alternatives, and the legacy-use lint boundary.
- [Styles](app/styles.md): shared tokens, semantic HTML, component composition,
  and [Clerk customization](app/styles.md#clerk-customization).
- [UI layering](app/layering.md): scenario choices, implementation links, and checks.
- [ResizeObserver](app/resize-observer.md): the lint ban, orchestrating layout
  follow-ups in the causing command, and CSS layout and measurement ownership.
- [onRejection](app/signals/onRejection.md): error-callback misuse, loadable-owned
  request state, and reviewed infrastructure exceptions.
- [withCleanup](app/signals/withCleanup.md): cleanup anti-patterns, derived request
  state, resource ownership, and the reduction-only legacy-use lint boundary.
- [settle and bestEffort](app/signals/settle.md): settled-result and swallowed
  failure anti-patterns, notification-driven state, and the reduction-only
  legacy-use lint boundary.
- [Platform testing](app/app-testing.md): real page setup, user-visible assertions,
  and [deployed preview access](app/app-testing.md#deployed-preview-access).

## iOS

- [iOS development](ios/ios-development.md): package boundaries, state owners,
  concurrency, native interaction, persistence, and verification.
- [iOS ccstate](ios/ios-ccstate.md): Swift graph construction, shared Task reads,
  SwiftUI bindings, commands, invalidation, cancellation, and native adapters.
- [Mobile design specification](../mobile/design/README.md): unified mobile
  product design principles, UX flows, copy, and verification contracts shared
  across iOS and Android.
- [Mobile Design System](ios/mobile-design-system.md): iOS design-system guide:
  shared mobile design/copy parity, Web color roles, iOS tokens, Liquid Glass and HIG
  boundaries, Lucide assets, SwiftUI components, and catalog previews.
- [Native SwiftLint rules](ios/ios-lint.md): graph, render, accessor, transport,
  and failure boundaries, native allowances, and static-analysis limits.
- [iOS testing](ios/ios-testing.md): native entry points, package contracts,
  observable assertions, layout synchronization, isolation, and device acceptance.
- [iOS setup and CI](../ios/README.md): local commands and required checks.

## Android

- [Android development](android/android-development.md): native ownership,
  concurrency, shared design sources, and service/release boundaries.
- [Mobile design specification](../mobile/design/README.md): unified mobile
  product design principles, UX flows, copy, and verification contracts shared
  across iOS and Android (remaining unmigrated Android chapters live under
  `android/design/` and are indexed in `mobile/design/README.md`).
- [Android Design System](android/android-design-system.md): Android engineering
  design-system guide: shared mobile design/copy parity on Material 3 mechanics, Web
  color roles, tokens, Lucide assets, composable index, platform boundaries, and catalog.
- [Android local storage](android/android-local-storage.md): storage selection,
  workspace identity, backup, and recovery.
- [CCState principles on Android](android/android-ccstate.md): single-source
  state, native derivation/actions, coroutine ownership and lifecycle collection.
- [Android testing](android/android-testing.md): public boundaries, causal
  synchronization, host Compose tests, and device acceptance.
- [Android setup and CI](../android/README.md): toolchain and verification commands.

## Desktop

- [Desktop testing](desktop/desktop-testing.md): native application entry points,
  packaged acceptance, and release contracts.

## API

- [API ccstate](api/api-ccstate.md): derived reads, explicit writes, graph
  construction, database ownership, cancellation, and entry-owned orchestration.
- [API performance diagnosis](api/performance.md): request latency, database
  load, critical paths, and how to validate a proposed improvement.
- [Database guide](api/database.md): concurrency, atomic SQL, transaction
  ownership, external effects, recovery, transaction lint, and
  [trigger policy](api/database.md#database-triggers), with routes to migration
  workflows and [Drizzle query contracts](api/query-contracts.md).
- [API testing](api/api-testing.md): real route clients, auth, external mocks,
  persistent state, and observable HTTP contracts.

## Runner

- [Guest process lifecycle](runner/runner-guest-process-lifecycle.md): containment,
  process ownership, reuse, and operation lifetime.
- [Runner host configuration](runner/runner-host-configuration.md): validated
  host-local capacity and configuration ownership. Local configuration and log
  checks live in [Runner operating instructions](../crates/runner/README.md).
- [Home reuse and native session continuity](runner/home-history-restore-telemetry.md):
  current-input reconciliation, session selection, cancellation, publication,
  and timing semantics.
- [Home cache format version upgrade SOP](runner/home-cache-format-version-upgrade.md):
  change classification, on-demand in-Guest `formatVersion` upgrade contract,
  security invariants, and two-release retirement gates.
- [Offline Session archive format](runner/session-archive-format.md):
  single-file `.tar.zst` Session archive contract, lock-scoped offline export,
  and failure outcomes.
- [Guest memory policy](runner/runner-memory-policy.md): workload sharing and
  reclaim protection.
- [Runner architectures](runner/runner-multi-architecture.md): artifact pairing,
  build, deployment, and architecture selection.
- [Runner reactor progress](runner/runner-reactor-progress.md): independently
  scheduled work, shared-resource progress, cancellation, and shutdown.
- [Guest/Runner transport](runner/runner-rpc-transport.md): control versus RPC
  placement, bounded framing, exact-assignment authority, and resource lifetime.
- [Run WebSocket application protocol](runner/run-websocket-application-protocol.md):
  proposed readiness, request correlation, resource limits, and reconnect semantics
  for authenticated Run channels.
- [MITM addon contracts](runner/mitm-addon-contracts.md): credential boundaries,
  framing, logging, and bounded protocol inspection.
- [Rust testing](runner/rust-testing.md): crate integration tests, Runner owner
  targets, coverage, and native verification.
- [MITM addon testing](runner/mitm-addon-testing.md): the locked Python environment,
  test boundaries, and executable addon coverage.
