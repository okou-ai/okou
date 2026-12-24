import { command, computed, state, type Command } from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { detach, Reason } from "../utils.ts";
import {
  catchUpChatThreadEventSource$,
  optimisticChatThreadCreateIds$,
} from "./chat-thread-event-sourcing.ts";

// A list receipt can retire the optimistic creation before the first input
// is sent. Keep this ownership across route changes and independent of reads.
interface FirstSubmission {
  readonly threadId: string;
}
const submissions$ = state<readonly FirstSubmission[]>([]);

export const pendingChatThreadActions$ = computed(
  (get): ReadonlySet<string> => {
    const creating = get(optimisticChatThreadCreateIds$);
    const submissions = get(submissions$);
    if (!submissions.length) {
      return creating;
    }
    const pending = new Set(creating);
    for (const submission of submissions) {
      pending.add(submission.threadId);
    }
    return pending;
  },
);

export function chatThreadActionsPending(threadId: string) {
  return computed((get) => {
    return get(pendingChatThreadActions$).has(threadId);
  });
}

const releaseSubmission$ = command(({ set }, submission: FirstSubmission) => {
  set(submissions$, (active) => {
    return active.filter((item) => {
      return item !== submission;
    });
  });
});

export function withFirstSubmission<
  Input extends { readonly body: { readonly threadId: string } },
  Result,
>(submit$: Command<Promise<Result>, [Input, AbortSignal]>) {
  return command(async ({ get, set }, input: Input, signal: AbortSignal) => {
    signal.throwIfAborted();
    const submission = { threadId: input.body.threadId };
    set(submissions$, (active) => {
      return [...active, submission];
    });
    const [result] = await Promise.allSettled([set(submit$, input, signal)]);
    if (signal.aborted) {
      set(releaseSubmission$, submission);
      signal.throwIfAborted();
    }
    set(releaseSubmission$, submission);
    // Only a lagging list needs a catch-up. Never retry the input on a
    // synchronization failure or tie its outcome to the list read.
    if (get(optimisticChatThreadCreateIds$).has(submission.threadId)) {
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
