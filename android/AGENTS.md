# Android Development

Apply the repository-wide instructions and read
[Android development](../docs/android/android-development.md),
[CCState principles on Android](../docs/android/android-ccstate.md), and
[Android testing](../docs/android/android-testing.md) for changed surfaces.
Setup and commands live in [README.md](README.md).
For persisted state, also read [Android local storage](../docs/android/android-local-storage.md).

- Implement and review Android product UI against the
  [Android design specification](design/README.md#maintaining-the-specification).
  Before adding product UI or changing its specified behavior or presentation,
  add or update the relevant design section. Verify the implementation against
  the specification and its acceptance scenarios.
- Use Kotlin and Jetpack Compose. Preserve CCState's single source of truth,
  derived values, semantic actions, render purity and explicit resource owners.
  TypeScript syntax, graph internals and runtime parity are not Android contracts.
- Prefer native StateFlow/Flow, Compose State, ordinary state holders and
  ViewModels. Do not add a dependency engine, AbortSignal analogue or generic
  command framework without a demonstrated application requirement.
- Keep mutable state private and expose immutable values/read-only observation.
  Derive related values from the same snapshot; update coupled fields together.
  StateFlow equality conflation is intentional, not a lossless event log.
- UI forwards semantic actions to its owner. Use ordinary methods and suspend
  functions; keep pure derivation free of IO. Do not start business work during
  recomposition or synchronize duplicate mutable state with UI effects.
- Every coroutine, stream and resource has an actual owner. Use structured
  concurrency and native Job cancellation; propagate CancellationException.
  Shared business work can outlive a UI collector. Choose sharing policies by
  lifetime, not a universal WhileSubscribed timeout.
- Collect Flow in Android UI with collectAsStateWithLifecycle. Keep editing/IME,
  focus, scrolling and presentation state with native controls/state holders.
  ViewModel retention, UI visibility and process restoration are different.
- Keep pure Kotlin domain/state holders independent of Android UI types.
  Introduce repositories/use cases when actual data and shared logic need them,
  not as empty layers around the scaffold.
- Use the generated Material 3 color scheme, Geist and official brand assets.
  Regenerate colors with the Android theme generator. Android owns geometry and accessibility.
  Use string resources and preserve user content verbatim.
- Keep components private except the reviewed MAIN/LAUNCHER and system share
  entries. Preserve source-manifest auditing and Semgrep's rejection of
  unreviewed findings. New public routes and Intent handling need security
  review.
- When no Android SDK is installed locally, do not install it or run Android
  SDK-dependent tests, lint, or builds locally; run applicable SDK-free checks
  (such as non-SDK Python policy/script tests or theme verification) and let CI
  (`ci-gate-android`) run Android SDK/Gradle verification. When a local Android
  SDK is installed, run applicable README checks via `bash android/scripts/gradle.sh`
  (memory-adaptive heap and local daemon reuse); in memory-constrained local
  sandboxes (~4 GiB RAM, no swap), scope iterative runs to formatting, relevant
  policy/script tests, and targeted JVM tests or lint rather than the full
  unsharded suite, and rely on CI for full sharded JVM and managed-device gates.
  Use Spotless/ktfmt and Android lint without broad suppressions/baselines. Test
  current public state/actions and lifecycle outcomes; do not retain tests solely
  to mimic a replaced TS mechanism.
- Android is pre-launch (not publicly released on an app store): do not add
  Android API backward-compatibility shims, response transforms, or retired
  route bindings. When an API contract change breaks older Android builds, raise
  `minimumSupportedVersion` directly in
  `turbo/apps/api/src/lib/android-client-compatibility.json` instead (see
  [Android Contract Gate](../docs/deployment-compatibility.md#android-contract-gate)).
- Distinguish a local preview, passing tests/build, device acceptance, remote
  writes and store publication. Report only the stages actually verified.
