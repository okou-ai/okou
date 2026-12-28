import type { ChatThreadDraft } from "@okouai/api-contracts/contracts/chat-threads";
import { command, state, type Command } from "ccstate";
import { currentOrgInfo$, currentUserInfo$ } from "../auth.ts";
import { withCleanup } from "../utils.ts";
import {
  createDraftSignals,
  createRestoredAttachment,
  type DraftSignals,
} from "./chat-draft.ts";
import { createDraftSync } from "../chat-page/chat-thread-remote-signals.ts";
import {
  userMessageDraftState,
  type RestoredDraftState,
} from "./user-message-document-codec.ts";

export interface WorkspaceDraftEntry {
  readonly hasUnsavedChanges$: ReturnType<
    typeof createDraftSync
  >["hasUnsavedChanges$"];
  readonly draft: DraftSignals;
  readonly load$: Command<Promise<void>, [AbortSignal]>;
  readonly queueDraftSync$: Command<Promise<void>, [AbortSignal]>;
  readonly cancelDraftSync$: Command<void, []>;
  readonly flushDraftClear$: Command<
    Promise<void>,
    [Promise<void>, AbortSignal]
  >;
}

const workspaceDraftCache$ = state(new Map<string, WorkspaceDraftEntry>());

export function createWorkspaceDraftSignals(): WorkspaceDraftEntry {
  const draft = createDraftSignals();
  const sync = createDraftSync(draft, null);
  const load$ = sync.withRealtime(
    createWorkspaceDraftLoad(draft, sync.queueDraftSync$, sync.readInitial$),
  );
  return { draft, load$, ...sync };
}

export const ensureDraft$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<WorkspaceDraftEntry> => {
    const [org, user] = await Promise.all([
      get(currentOrgInfo$),
      get(currentUserInfo$),
    ]);
    signal.throwIfAborted();
    const scope = JSON.stringify([org?.id, user?.id]);
    const cache = get(workspaceDraftCache$);
    const existing = cache.get(scope);
    if (existing) {
      return existing;
    }

    const created = createWorkspaceDraftSignals();
    const entry: WorkspaceDraftEntry = {
      draft: created.draft,
      hasUnsavedChanges$: created.hasUnsavedChanges$,
      load$: created.load$,
      queueDraftSync$: created.queueDraftSync$,
      cancelDraftSync$: created.cancelDraftSync$,
      flushDraftClear$: created.flushDraftClear$,
    };
    const next = new Map(cache);
    next.set(scope, entry);
    set(workspaceDraftCache$, next);
    return created;
  },
);

function createWorkspaceDraftHandoffSync(
  draft: DraftSignals,
  queueDraftSync$: WorkspaceDraftEntry["queueDraftSync$"],
) {
  return command(
    async (
      { get, set },
      restored: RestoredDraftState | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (!get(draft.composerDraftHandoff$)) {
        return;
      }
      // Finishing consumes and applies the handoff before its first await.
      // Persist that domain change even if attachment reconciliation rejects.
      // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261228: pre-existing frontend withCleanup only. No new usages.
      await withCleanup(
        set(draft.finishComposerDraftHandoff$, restored, signal),
        () => {
          if (!signal.aborted) {
            return set(queueDraftSync$, signal);
          }
          return undefined;
        },
      );
    },
  );
}

function createWorkspaceDraftLoad(
  draft: DraftSignals,
  queueDraftSync$: WorkspaceDraftEntry["queueDraftSync$"],
  readInitial$: Command<Promise<ChatThreadDraft | null>, [AbortSignal]>,
) {
  const finishHandoff$ = createWorkspaceDraftHandoffSync(
    draft,
    queueDraftSync$,
  );
  const load$ = command(
    async (
      { get, set },
      initial: ChatThreadDraft | undefined,
      signal: AbortSignal,
    ) => {
      const hasLocalDraft = (): boolean => {
        return (
          get(draft.hasLocalInput$) ||
          get(draft.attachments$).length > 0 ||
          get(draft.voiceClipIds$).length > 0
        );
      };
      const handoff = get(draft.composerDraftHandoff$);
      if (hasLocalDraft() && !handoff) {
        return;
      }
      if (handoff && !handoff.needsRemoteMerge) {
        await set(finishHandoff$, null, signal);
        return;
      }

      const remote = initial ?? (await set(readInitial$, signal));
      const restoredDraft = remote ? userMessageDraftState(remote) : null;
      signal.throwIfAborted();

      if (get(draft.composerDraftHandoff$)) {
        await set(finishHandoff$, restoredDraft, signal);
        return;
      }

      // The composer is interactive while the remote draft loads. Preserve any
      // input the user added after the request started instead of replacing it
      // with the older server snapshot.
      if (hasLocalDraft()) {
        return;
      }

      if (!restoredDraft) {
        return;
      }

      const attachments = restoredDraft.attachments.map(
        createRestoredAttachment,
      );
      // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261228: pre-existing frontend withCleanup only. No new usages.
      await withCleanup(
        set(
          draft.seed$,
          {
            content: restoredDraft.content,
            userMessage: restoredDraft.userMessage,
            attachments,
          },
          signal,
        ),
        () => {
          // Save only actual removals, including a user removal during rebuild.
          // A sibling rebuild failure must not strand a confirmed 404 in storage.
          if (
            !signal.aborted &&
            attachments.some((attachment) => {
              return !get(draft.attachments$).includes(attachment);
            })
          ) {
            return set(queueDraftSync$, signal);
          }
          return undefined;
        },
      );
    },
  );
  return load$;
}

export const clearComposerDraft$ = command(
  async ({ set }, signal: AbortSignal) => {
    const entry = await set(ensureDraft$, signal);
    set(entry.draft.clear$);
    await set(entry.flushDraftClear$, Promise.resolve(), signal);
  },
);
