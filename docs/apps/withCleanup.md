# Why Platform bans `withCleanup`

**What would still be broken after a page reload?** If the page is usable
again, remove the failure callback. Let the original error propagate. Keep the
steps required for a successful operation in the normal flow. Do not add a
`finally`, a replacement wrapper, an automatic reload, or a new lint waiver.

## Why skip frontend cleanup on failure?

1. **Cleanup can fail too.** A request that repairs a failed save can lose its
   response or need another repair. Closing the tab can interrupt either
   request. A failing finalizer can even hide the original error.
2. **A reload usually restores the page.** A rare failure can leave temporary
   state behind. If reloading clears it and lets the user try again, avoid
   adding another failure path to every operation. A reload need not recover
   every unsaved edit.
3. **The server can guarantee consistency.** For resources that outlive a tab,
   make the server responsible for the invariant. Commit related changes in
   one transaction, expire abandoned leases, or reclaim orphaned resources
   with an idempotent job. These work even if the client never comes back.

## Examples of callbacks to remove

| Operation                                                             | What to drop on failure                                                                                                                                                   |
| --------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Paste a message with attachments or fork a chat into a draft          | An extra save when attachment recovery fails. The unsaved paste or fork reference may disappear on reload.                                                                |
| Restore a draft with a deleted attachment                             | A repair request solely to prevent another 404. The stale reference can recur. If it must disappear permanently, enforce that on the server.                              |
| Accept an invitation, create a workspace, or disconnect a Link wallet | A forced refresh after a failed request. Read the authoritative state on the next load. Never replay a mutation to find out whether it committed.                         |
| Open a chat or copy a selection                                       | Resetting the losing metadata lookup or repairing a temporary copy counter. Keep the check that prevents an old result from changing a new selection.                     |
| Copy rich text or preview a file                                      | Restoring a temporary editor and selection or releasing a preview reader lock on every error. Keep the normal copy and preview size limit.                                |
| Connect Telegram or follow a signed link                              | Extra disposal of account listeners and authorization handshakes. Keep account checks and normal handoff.                                                                 |
| Subscribe to Ably, detach a channel, or wait for readiness            | Repeating unsubscribe, detach, listener removal, or pending-wait bookkeeping after failure. Preserve normal subscription lifetimes.                                       |
| Read, create, append, update, or delete local voice drafts            | A separate failure callback to close IndexedDB after each operation. Deleting a draft the user discarded remains an explicit action.                                      |
| Detect speech, load an audio worklet, or display the level meter      | Extra failure callbacks for the model session, module URL, and audio monitor.                                                                                             |
| Record or stop voice input                                            | Two overlapping microphone resets on PCM completion and Stop. On normal Stop, flush the last samples and end the current recording. Discard still stops capture directly. |

**Two useful boundaries**

- Works should become interactive as part of page readiness. Avoid tying that
  transition to every background integration check finishing successfully.
- A preopened Discord, Link, or Telegram authorization window can survive a
  reload of its opener. Give the opener responsibility for the unused window
  until navigation hands it off. Keep this behavior without adding new uses of
  `withCleanup`.

## How the helper behaves

The [implementation](../../turbo/apps/platform/src/signals/utils.ts) awaits a
Promise, then awaits its cleanup callback in `finally`, on fulfillment or
rejection, including cancellation.

- It does not cancel the operation, stop a losing race branch, or establish an
  AbortSignal owner.
- Cleanup delays settlement. If it throws or rejects, its error replaces the
  successful result or original failure, including an abort.
- A synchronous throw while evaluating the Promise argument happens before the
  helper runs, so its callback cannot release resources acquired before that
  throw.
- Invalidating a resource is not the same as awaiting its refreshed value.

For request state and error handling, see [Platform ccstate](../app/platform-ccstate.md),
[asynchronous ownership](../app/platform-ccstate.md#asynchronous-ownership),
[request state versus business state](../react.md#separate-loading-state-from-business-state),
[onRejection](../app/signals/onRejection.md) and [tapError](../app/signals/tapError.md).

## Anti-patterns and correct alternatives

### Manual loading and error state, even when disguised as an ID or draft

Do not set `busy = true` before a request and clear it afterward. An invitation
ID, saving connector slug, pending-map placeholder, or submit-only audience
"draft" is also duplicate request state if it exists only to show pending UI.
Renaming a boolean does not change its lifetime.

Use `useLoadableSet` in the view invoking a command, or `useLoadable` for an
async computed resource. Keep the actual operation rejecting on failure; observing a Promise
wrapped in `settle`, `tapError`, or another success-producing fallback does not
recover the real error state.

```tsx
// The command returns/awaits the complete save operation, including accept().
const [saveState, save] = useLoadableSet(saveSettings$);
return (
  <Button
    disabled={saveState.state === "loading"}
    onClick={() => detach(save(values, pageSignal), Reason.DomCallback)}
  >
    Save
  </Button>
);
```

Keep typed API requests in `apiClient$` + `accept`, with explicit accepted
statuses and the real owner signal. Let the common boundary handle unexpected
API errors; do not clear loading into a fabricated `error`, show a duplicate
toast, or infer a server outcome from a cancelled response.

For row-specific feedback, let the row view own its action hook. Do not save
command Promises in signals, publish a global progress loadable, or pass action
loadables between views. Repeated cards can submit the same protocol idempotency
key; the server owns deduplication and the persisted result. A hook does not
provide cancellation or resource ownership: keep the appropriate AbortSignal,
session identity, and teardown at the real owner without introducing an action
mutex to model request UI.

### Collapsing a business session into request loading

Separate a short authorization-start request from the longer approval session.
A completed start request can leave a valid session waiting for user input;
treating the entire session's pending Promise as "starting" hides the code or
input form behind a spinner. Likewise, one polling HTTP request is not a new
authorization phase.

Derive request feedback from each actual operation. Preserve protocol facts
such as the device code, pending approval, explicit denial or expiry, attempt
identity, and session owner. Preserve copying/deleting progress and records of
already rescued workflows so retries do not copy twice. Independent unsent
text, selections, annotations, and identity-scoped drafts remain business data.
Do not erase them merely because a request failed.

Keep startup and polling request feedback in the owning view while signals
retain the authorization session and its cancellation boundary. Removing
loading/error mirrors does not justify deleting domain contracts, annotation
facts, idempotent draft recovery, or resource owners.

### Ad-hoc cancellation wrappers and cleanup-driven ownership

Inherit the existing AbortSignal when lifetimes match. For independently
cancellable work, use a stable `resetSignal()` command at the owning scope and
pass the parent signal when the work belongs to that scope. Do not create a new
controller or Promise cancellation wrapper in a feature merely to clear state
when the caller stops waiting.

Await finite operations normally and check `signal.throwIfAborted()` before
subsequent effects where required. A shared computed Promise can outlive one
reader: cancelling that reader must not cancel independently owned shared work.
Native `Promise.race` only selects an outcome; it does not stop losing work.
If losing branches really must stop, their explicit owner must provide that
release path without cancelling shared work owned elsewhere.

Use `setLoop` / `setAbly*Loop$` for owner-scoped background loops and
`waitLoopUntil` / `waitAbly*LoopUntil$` when later work needs completion. A
background starter means started, not subscribed, loaded, or complete. Retain
readiness requirements and retry semantics. Keep `detach` at actual DOM or
background boundaries; neither a loadable nor cleanup makes floating work safe.

[PR #41846](https://github.com/okou-ai/okou/pull/41846) removes
`waitForOperation` and `raceWithCancellation` in favor of direct awaiting and
native races. It deliberately does not introduce a replacement helper or force
an independently owned Promise to settle when its reader cancels.

### Treating invalidation as unconditional end-of-command cleanup

Choose invalidation timing from the mutation contract, not from where the
outer Promise happens to settle:

- If mutation success establishes the change, invalidate immediately after that
  accepted mutation, before unrelated callbacks or navigation that can fail.
  Do not delay all refreshes until an outer workflow succeeds.
- If a mutation can commit despite a lost response or cancellation, read the
  authoritative state on reload or follow existing change notifications.
  A rejected response alone cannot establish whether the mutation committed.
- In a parallel batch, `Promise.all` rejects on the first failure while other
  writes may still run. One finalizer at that point is not an "all writes
  finished" boundary. Define per-write invalidation or a real batch completion
  contract without swallowing the original errors.
- Invalidation alone does not guarantee a fresh read has completed. Await the
  authoritative read separately when subsequent business work needs its value.

The recent connector audit distinguished a successful connect followed by a
failed callback from a connect that never succeeded; it also identified early
`Promise.all` rejection as a refresh-timing hazard. PR #42092 demonstrates the
complementary model: persisted server results and notifications, not a local
callback-failed flag, determine card state.

### Mixing in-flight deduplication, successful caching, and rollback

These are separate responsibilities:

| Responsibility       | Correct lifetime                                                                           |
| -------------------- | ------------------------------------------------------------------------------------------ |
| Resource ownership   | Keep acquired resources and teardown at their real owner; do not cache action Promises.    |
| Successful cache     | Commit only a successful result, scoped to identity and invalidation generation.           |
| Retry                | Allow a new attempt after failure; do not accidentally retain a rejected entry forever.    |
| Draft or domain data | Commit, reconcile, and release according to its business contract, not request settlement. |

A successful cached resource is different from a command's loading/error state.
Keep action results in the invoking view's hook. Preserve identity checks that
prevent an old operation from mutating a replacement session. Do not retain a
Promise slot or add a command mutex merely to share button feedback.

For pagination, commit the returned page and cursor after success rather than
advancing first and relying on cleanup to restore them. For attachment recovery,
retain successfully established resource facts and make retries idempotent:
PR #42119 specifically preserves annotations, avoids appending/uploading
originals again, and allows failed resource lookups to retry. Do not replace
these semantics with either blanket rollback or permanent failure caching.

## Real disposal still needs a home

Put normal teardown in the action or adapter that owns the resource. For
example, stopping a recording should stop its tracks even when the user keeps
the page open. That fact alone does not justify an extra failure callback.

For a resource that survives a reload, establish who owns it before and after
handoff. If a resource belongs to a particular session, check its identity so
a late completion cannot release its replacement. Keep mandatory release
steps in the owning protocol and keep durable recovery on the server.

See [resource lifetimes](../react.md#pair-acquisition-with-teardown).

## Existing ESLint waivers

`ccstate/no-with-cleanup` rejects new runtime references, including aliases,
namespace access, and re-exports. Only frontend references that predate the
20261228 cutoff carry a next-line waiver.

```ts
// eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261228: pre-existing frontend withCleanup only. No new usages.
```

Remove the waiver and any unused import when deleting a reference. Do not
copy a waiver, expand the work inside a legacy call, or move it to another
file to preserve the count.
