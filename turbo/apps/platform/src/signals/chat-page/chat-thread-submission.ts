import { command, computed, state, type Command } from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { detach, Reason } from "../utils.ts";
import {
  catchUpChatThreadEventSource$,
  optimisticChatThreadCreateIds$,
} from "./chat-thread-event-sourcing.ts";

// List visibility can precede the first input and outlive a delete request.
// Own both operations across route changes, independently of list reads.
interface ThreadOperation {
  readonly kind: "first-input" | "delete";
  readonly threadId: string;
}
const operations$ = state<readonly ThreadOperation[]>([]);

// An unconfirmed creation may itself need a retry. Only deletion prevents it.
export const deletingChatThreadIds$ = computed((get): ReadonlySet<string> => {
  return new Set(
    get(operations$).flatMap((operation) => {
      return operation.kind === "delete" ? [operation.threadId] : [];
    }),
  );
});

export const pendingChatThreadActions$ = computed(
  (get): ReadonlySet<string> => {
    const creating = get(optimisticChatThreadCreateIds$);
    const operations = get(operations$);
    if (!operations.length) {
      return creating;
    }
    const pending = new Set(creating);
    for (const operation of operations) {
      pending.add(operation.threadId);
    }
    return pending;
  },
);

export function chatThreadActionsPending(threadId: string | undefined) {
  return computed((get) => {
    return (
      threadId !== undefined && get(pendingChatThreadActions$).has(threadId)
    );
  });
}

const releaseOperation$ = command(({ set }, operation: ThreadOperation) => {
  set(operations$, (active) => {
    return active.filter((item) => {
      return item !== operation;
    });
  });
});

export function withPendingChatThreadActions<Input, Result>(
  action$: Command<Promise<Result>, [Input, AbortSignal]>,
  operationFor: (input: Input) => ThreadOperation,
) {
  return command(async ({ get, set }, input: Input, signal: AbortSignal) => {
    signal.throwIfAborted();
    const operation = operationFor(input);
    set(operations$, (active) => {
      return [...active, operation];
    });
    const [result] = await Promise.allSettled([set(action$, input, signal)]);
    if (signal.aborted) {
      set(releaseOperation$, operation);
      signal.throwIfAborted();
    }
    set(releaseOperation$, operation);
    // Only a lagging list needs a catch-up. Never retry the input on a
    // synchronization failure or tie its outcome to the list read.
    if (
      operation.kind === "first-input" &&
      get(optimisticChatThreadCreateIds$).has(operation.threadId)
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
    return result.value;
  });
}

export function withFirstSubmission<
  Input extends { readonly body: { readonly threadId: string } },
  Result,
>(submit$: Command<Promise<Result>, [Input, AbortSignal]>) {
  return withPendingChatThreadActions(submit$, (input) => {
    return { kind: "first-input", threadId: input.body.threadId };
  });
}
