import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { rootSignal$ } from "../root-signal.ts";
import { detach, Reason } from "../utils.ts";
import {
  catchUpChatThreadEventSource$,
  chatThreadMetaMap$,
  optimisticChatThreadCreateIds$,
} from "./chat-thread-event-sourcing.ts";

// List visibility can precede the first input and outlive a delete request.
// Own both operations across route changes, independently of list reads.
interface ThreadOperation {
  readonly kind: "first-input" | "delete";
  readonly threadId: string;
}
const operations$ = state<ReadonlyMap<string, ThreadOperation["kind"]>>(
  new Map(),
);

// The draft composer and a neighboring pin can target a deleting chat even
// when that chat's own controls are disabled.
export const reportPendingChatDeletion$ = command(
  ({ get }, threadId: string) => {
    if (get(operations$).get(threadId) === "delete") {
      toast.info(
        i18n.t(($) => {
          return $.projects.deletingThreads;
        }),
      );
    }
  },
);

// A failed creation may itself need a retry before the list confirms it.
// Only an active submission or deletion blocks that retry.
export const inFlightChatThreadIds$ = computed((get): ReadonlySet<string> => {
  return new Set(get(operations$).keys());
});

export const pendingChatThreadActions$ = computed(
  (get): ReadonlySet<string> => {
    const creating = get(optimisticChatThreadCreateIds$);
    const inFlight = get(inFlightChatThreadIds$);
    return inFlight.size ? new Set([...creating, ...inFlight]) : creating;
  },
);

export function showMissingChat() {
  toast.error(
    i18n.t(($) => {
      return $.chat.thread.notFound;
    }),
  );
}

// An Undo toast, composer or recovery request can outlive the chat itself.
export const chatThreadActionTarget$ = command(({ get }, threadId: string) => {
  return get(pendingChatThreadActions$).has(threadId)
    ? undefined
    : get(chatThreadMetaMap$).get(threadId);
});

export function chatThreadActionsPending(threadId: string | undefined) {
  return computed((get) => {
    return (
      threadId !== undefined && get(pendingChatThreadActions$).has(threadId)
    );
  });
}

const releaseOperation$ = command(({ set }, threadId: string) => {
  set(operations$, (active) => {
    const next = new Map(active);
    next.delete(threadId);
    return next;
  });
});

export function withPendingChatThreadActions<Input>(
  action$: Command<Promise<boolean | void>, [Input, AbortSignal]>,
  operationFor: (input: Input) => ThreadOperation,
) {
  return command(async ({ get, set }, input: Input, signal: AbortSignal) => {
    signal.throwIfAborted();
    const { threadId, kind } = operationFor(input);
    // Retained drafts only reveal their original chat ID after preparation.
    // Check and claim it together, before either request can start.
    const active = get(operations$);
    if (active.has(threadId)) {
      if (kind === "first-input") {
        set(reportPendingChatDeletion$, threadId);
      }
      return false;
    }
    if (
      kind === "delete" &&
      get(optimisticChatThreadCreateIds$).has(threadId)
    ) {
      return false;
    }
    set(operations$, new Map(active).set(threadId, kind));
    const [result] = await Promise.allSettled([set(action$, input, signal)]);
    if (signal.aborted) {
      set(releaseOperation$, threadId);
      signal.throwIfAborted();
    }
    set(releaseOperation$, threadId);
    // Only a lagging list needs a catch-up. Never retry the input on a
    // synchronization failure or tie its outcome to the list read.
    if (
      kind === "first-input" &&
      get(optimisticChatThreadCreateIds$).has(threadId)
    ) {
      detach(
        set(catchUpChatThreadEventSource$, get(rootSignal$)),
        Reason.Daemon,
        "first chat submission",
      );
    }
    if (result.status === "rejected") {
      throw result.reason;
    }
    return result.value !== false;
  });
}

export function withFirstSubmission<
  Input extends { readonly body: { readonly threadId: string } },
>(submit$: Command<Promise<boolean | void>, [Input, AbortSignal]>) {
  return withPendingChatThreadActions(submit$, (input) => {
    return { kind: "first-input", threadId: input.body.threadId };
  });
}
