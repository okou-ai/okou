import { command } from "ccstate";
import { pickEnqueuedChatThread$ } from "./chat-thread-queue-drain.service";
import { wakeThreadInput$ } from "./runner-input.service";

// A request owns the immediate pick. The durable queue also survives a lost
// HTTP response or an active run that cannot yet receive its next input.
export const dispatchChatAction$ = command(
  async ({ set }, orgId: string, chatThreadId: string, signal: AbortSignal) => {
    const result = await set(
      pickEnqueuedChatThread$,
      { orgId, chatThreadId },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind !== "launched" && result.kind !== "org-full") {
      await set(wakeThreadInput$, chatThreadId, signal);
    }
  },
);
