# Platform ccstate and Runtime Boundaries

For component lifetimes, stable refs, and cleanup, read
[React effects](../react.md#effects-and-ownership) and
[cache ownership](../react.md#cache-and-resource-lifetimes). Server graphs
follow [API ccstate](../api/api-ccstate.md).

Platform uses error severity throughout its ESLint policy. `--max-warnings 0`
remains a guard against warnings introduced by dependencies. Oxlint owns the
general rules; ESLint owns the custom lifecycle and import boundaries.

## Signals and Commands

Create writable state and commands once per owner. Use the module for shared
state or call the factory from the setup that owns the page, thread or dialog.
A `computed` can select an existing instance by ID. Creating a new group on
each recomputation can reset a draft or replace subscriptions on an unrelated refresh.
Keep changing IDs and query parameters as inputs to the read. A read can
run again, so put writes such as creating a remote session in a command.

- `ccstate/no-state-in-computed` rejects direct `state()` calls in a computed
  callback. Check factories and per-row callbacks in review. A new instance
  needs its own [identity and lifetime](../react.md#own-signals-outside-render).
- `ccstate/no-mutate-computed-input` rejects property assignments, updates and
  deletes on a computed's `get()` result, including through simple `const`
  aliases. Treat inputs as read-only even through helpers and collections.
  Return derived data or have a command update the owning state.
- `ccstate/no-command-in-command` prohibits constructing a command inside
  another command. Pass changing values as arguments to an existing command.

Call `get` and `set` directly inside their callback. Never pass them to a
helper, even through an object or closure.

Use a computed read for data that should load on demand. Read its reactive
inputs there so ccstate can memoize the result and invalidate it when they
change. When a state value is itself a function, write
`set(cleanup$, () => cleanupFn)`. Passing `cleanupFn` directly invokes it as
an updater.

### Writable state in function results

Keep writable `State<T>` inside its owner. This applies to private helpers,
methods, callbacks, and signal factories. Return values, computed reads and
commands that perform domain actions. Preserve the original scope and reset
conditions when moving writes behind commands.

```ts
function createCounter() {
  const count$ = state(0);
  return {
    value$: computed((get) => get(count$)),
    increment$: command(({ set }) => {
      set(count$, (n) => n + 1);
    }),
  };
}
```

Run `pnpm lint:state-returns` from the Platform or API package. The dedicated
`ccstate/no-state-return` pass uses the TypeScript project without the per-file
ESLint cache. It follows inferred and annotated results through promises,
fields, collections and further calls. A diagnostic such as
`return.load()<Promise>.draft$` identifies one path to a writable signal.
An argument accepting a State does not itself put that State in the result.

The 2026-12-24 Platform inventory is temporary and must reach zero. Each
`ccstate/no-state-return legacy` comment identifies one return path on the
next line. Delete the comment when removing that exposure. The checker rejects
unused markers and CI rejects additions against the merge base. Do not copy
an existing marker to another function.

## Requests

- Application API calls use `apiClient$`, an existing typed contract and
  `accept`. Commands pass their owner's signal to the operation. Pure computed
  reads use the ordinary client directly. Multipart bodies, STT and Web Push
  all have contracts.
- Public assets use `fetchResource`; presigned object uploads use
  `uploadResource` from the same transport boundary for native byte progress.
  Neither injects application tokens, client headers, or preview bypass headers.
  Fetch always omits cookies. Uploads require a cross-origin HTTP URL and use
  credential-free XHR, because XHR cannot omit same-origin cookies. Both preserve
  supplied headers, bodies, and cancellation. Initial locale loading may run
  before an application lifetime exists; its fetch signal can be undefined.
- `no-direct-fetch` rejects native fetch references. Only
  `lib/resource-fetch.ts` implements the native primitive.
- `ccstate/no-on-rejection` rejects unreviewed error callbacks. Derive request
  lifecycle from operation loadables rather than mirroring loading/error in
  mutable flags. See [onRejection](signals/onRejection.md) for misuse cases and
  narrow infrastructure exceptions.
- `signals/fetch.ts` only exposes API navigation/base signals.

### Handling API responses

Wrap each typed client call in [`accept`](../../turbo/apps/platform/src/lib/accept.ts)
with a nonempty list of accepted statuses. Include an error status only when
the contract gives it a domain outcome. For example, when a missing item is
an expected result, narrow the response before using the body.

```typescript
const result = await accept(
  client.get({ params: { id }, fetchOptions: { signal } }),
  [200, 404],
  signal,
);
return result.status === 404 ? null : result.body;
```

Let other failures propagate. The client and `accept` own error presentation,
including the handling of 401 and forced upgrades. Avoid replacement toasts,
manual retries, and catch-all empty results. Use `useLoadable` or
`useLoadableSet` for [request state](../react.md#separate-loading-state-from-business-state).

## Asynchronous ownership

Route setup owns `pageSignal$`. Read it in the component and pass the owner's
signal as the final positional argument to asynchronous commands. Use the client's
`fetchOptions.signal` at the HTTP boundary. After an uncancellable await,
call `signal.throwIfAborted()` before starting more work or committing effects.

Pass the owner's signal into code under `signals/`. Do not read `pageSignal$`
or `rootSignal$` with `get` there, even in setup commands, lifecycle helpers or
`onRef` callbacks. The caller must be able to choose the lifetime.
`ccstate/no-get-signal` checks reads of locally declared signal state. Under
`signals/` it also checks direct imports of these two signals, including
renamed imports and static namespace members.

Use the signal supplied by `onRef` for work tied to the mounted element. When
the element leaves, that signal has already aborted. If removal triggers a
follow-up such as measuring the remaining list, have the page or app pass its
signal into the ref factory and use it for that follow-up. See
[Use the owner that outlives the change](resize-observer.md#use-the-owner-that-outlives-the-change).

Do not add arbitrary application deadlines or wrap requests in `Promise.race`
to simulate cancellation. A race can stop the caller waiting while the
underlying work continues. Propagate the owner's `AbortSignal` to each
cancellable operation. Keep protocol timeouts in the transport or SDK that
owns retries.

Use a stable `resetSignal()` command for replaceable work. Starting with
`set(reset$, pageSignal)` cancels the previous attempt and binds the new one
to the page. A cancel action may call `set(reset$)` without starting work.
A parentless attempt needs an explicit owner that cancels the last attempt.
Long-running loops always need a parent.

### Pure reads

Read business inputs and the reload version in an async `computed`. Use the
ordinary client without an `AbortSignal`. Keep clients bound to a lifetime,
pending promises and loading flags out of state. ccstate tracks the current
computation, so a superseded response cannot replace the current result.

```ts
const reload$ = state(0);
const batch$ = computed(async (get) => {
  get(reload$);
  const client = get(apiClient$)(mailContract);
  const result = await accept(client.getBatch({ params: { batchId } }), [200]);
  return result.body;
});
```

The Platform type-aware lint pass also runs `ccstate/no-client-in-state`.
Keep API clients, factories and request functions that take an API client
factory out of writable state, including request methods on a stored object.
A closure can capture a lifetime even if the computed never mentions it.

An Ably event, a successful mutation or an explicit retry can increment
`reload$`. The view reads the result with `useLoadable`. Use `useLastLoadable`
or `useLastResolved` to keep the last value visible while refreshing the same
resource. Key the view by resource when switching items must clear the old
value. Register transcript card signals once per resource. Scrolling a card
out of the render window does not invalidate shared data.

### Reload scope

A consumer's first read loads its data. Mounting a page or attaching an Ably
subscription does not by itself make that data stale. Reload on attach only
when a gap could have missed a change and the protocol requires a catch-up.

Trace each reload dependency to the event that changes the result. List
membership, one item's details and its contents can change independently.
For an event with a resource ID, let each interested consumer match the ID
before reloading. A new item in a list should not refetch every open detail.
A broad invalidation is appropriate when the event really affects the whole
query, such as a change in workspace access.

When freshness matters, check both directions. A relevant change must become
visible, including during an in-flight read. An unrelated change should leave
the current request and view alone.

### Effects

A command owns writes, OAuth, live connections and DOM resources. Pass its
signal explicitly. If a command awaits a computed before committing a side
effect, check that the operation and selection still apply. A Git panel owns
its Iroh connection. Incoming messages and completed runs invalidate the
status and selected diff. Scrolling the transcript leaves both reads alone.

Reserve refs for work that needs the DOM element, such as painting an iframe
or measuring a viewport. Start background work in the command that opens
the relevant feature. A browser viewer starts its lease loop when opened.
A summary in chat needs no lease.

Await or return finite work. At a DOM callback that cannot await, use
`detach(save(signal), Reason.DomCallback)`. An empty catch or `void` leaves
the work outside [test teardown](app-testing.md#test-context-and-cleanup).

`ccstate/no-with-cleanup` prohibits new `withCleanup` usages. Existing references
have next-line waivers dated `20261022`; remove the waiver with the reference and
do not copy it to new work. See [withCleanup](signals/withCleanup.md) for the
anti-patterns and alternatives. A local `finally` is not a migration if it merely
moves duplicated loading/error state or redundant cancellation bookkeeping.

`ccstate/no-settle` and `ccstate/no-best-effort` prohibit new `settle` and
`bestEffort` usages. Existing references have next-line waivers dated
`20261029`; remove the waiver with the reference. See
[settle and bestEffort](signals/settle.md) for alternatives: let failures
propagate, derive request UI from loadables, and follow server change
notifications instead of rolling back optimistic state.

The `no-with-cleanup`, `no-settle`, `no-best-effort`, and `no-on-rejection`
rules track runtime references to the helper binding both through imports and
inside `signals/utils.ts`. Moving an existing wrapper into that module must
move its next-line waiver with the reference; centralization does not remove
legacy usage from the lint inventory. New unwaived references remain errors.

`readImageDimensions` inherits the workspace dialog signal. Load, decode error,
and cancellation all release the image listeners and object URL. Browser event
adaptation uses `createDeferredPromise`; it does not justify a file exemption.

Within ESLint's application scope, `new AbortController` is reserved for
`signals/utils.ts`, the browser polyfill, and the shared test context that owns
the root test lifetime. Individual tests inherit `context.signal` or use a
stable `resetSignal()` command. The `ccstate/no-create-child-abort-controller`
rule prohibits imperative child controller creation and is enforced as an error.

Periodic work and protocol waiting use the shared loop primitives: `setLoop` starts an
owner-scoped daemon, while `waitLoopUntil` waits for completion. The Ably
counterparts are `setAbly*Loop$` and `waitAbly*LoopUntil$`. They detach their
background work under the owner signal they are given. Explicitly background
startup flows call `detach` directly; finite command composition stays awaited.
Feature commands pass their real owner signal and do not detach starters again. Do not implement a loop containing
`sleep`, `delay`, or a timer, including through an import alias. Tests
should await an event or operation completion instead. Testing Library's
observable UI waits remain supported. Paging, stream reads, synchronous
iteration, and a loop waiting for an explicit event are not timed polling.

The existing global ESLint exclusions for `src/mocks` and most top-level
`src/__tests__` files also exclude those files from these rules. They still
follow the polling policy; their current loops iterate data or dispatch events.
`src/__tests__/authentication-startup.test.tsx` remains in scope for lifecycle
enforcement.
Raw primitives remain in the Web Animations, MSW, and Ably adapters that model
external browser/protocol lifetimes. These broad exclusions are separate from
the explicit primitive exceptions above.

Operations whose terminal error or result controls subsequent work use the
waiting entry point, which propagates failures without replaying the body. A
background `setLoop` behaves like `setInterval`: a failed round is reported like
detached work and the next round runs on schedule, never sooner than one
second later. A realtime loop drops a failed notification and waits for the
next one.

### Debounced and Throttled Commands

Create [scheduling wrappers](../../turbo/apps/platform/src/signals/utils.ts)
once per owner, outside render and invocation. Await the scheduled command
with the caller's signal last.

```typescript
const debouncedSearch$ = debounceCommand(search$, 300);
const throttledCatchUp$ = throttleCommand(catchUp$, 1000);
```

- `debounceCommand` restarts the quiet interval on each call. Superseded
  callers receive `AbortError`. Running work must honor its child signal.
  Keep an explicit cancel path when closing the UI without another call.
- `throttleCommand` runs an idle call immediately and serializes subsequent
  calls. Calls during a busy interval share one trailing execution with the
  latest arguments and a fixed deadline. Each caller can await its result.
  Use the third argument to partition by key. Pass the same owner's signal
  for all calls in a bucket. When readers share a longer-lived operation,
  pass its owner's signal to the command and check the reader's signal
  after awaiting the result, before applying it.

## Active module state

Constructor permissions apply only at their definition files:

| Owner                 | State               | Lifetime                                |
| --------------------- | ------------------- | --------------------------------------- |
| `signals/location.ts` | `LocationOverrides` | Browser location overrides              |
| `signals/log.ts`      | `LoggerRegistry`    | Application logging registry            |
| `signals/utils.ts`    | `PromiseTracker`    | Private bookkeeping used only in Vitest |

The existing shared test teardown owns `clearAllDetached()`; see
[Test context and cleanup](app-testing.md#test-context-and-cleanup).
It awaits detached work, including work registered during teardown, without
timed polling. Production does not collect promises.

`PromiseTracker` and its instance are private to `signals/utils.ts`. They are
internal bookkeeping for `detach()` and the same `clearAllDetached()` mechanism.
Do not export the class or instance, expose its collection, or introduce another
tracker for test cases. The constructor exception applies only to this private
implementation.

## Import boundaries

`no-restricted-imports` enforces runtime entry points. `@clerk/clerk-js` stays
behind `lib/clerk-runtime.ts` and is restricted in every form; `ably` stays
behind `lib/ably-realtime.ts` and permits type-only imports.

`@clerk/ui` is used only by the auth pages and account switching.
`src/clerk-ui.ts` is the single entry allowed to import it at runtime; it is
built as its own asset by `scripts/clerk-ui.ts` and requested
through `ensureClerkUiLoaded$`. Every other `src/**` module may import the
package for types only. `scripts/check-runtime-imports.node.mjs` asserts that
boundary from the real ESLint configuration. The entry must not use a lint
suppression, and other entries must not import the package at runtime.
