import { command } from "ccstate";
import { chatThreadMarkReadContract } from "@okouai/api-contracts/client/chat-threads";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  recordOptimisticReadMark$,
  settleReadMark$,
} from "./optimistic-chat-thread-read-marks.ts";

interface MarkReadArgs {
  readonly threadId: string;
}

export const markChatThreadRead$ = command(
  async (
    { get, set },
    { threadId }: MarkReadArgs,
    signal: AbortSignal,
  ): Promise<string | null> => {
    signal.throwIfAborted();
    const mark = set(recordOptimisticReadMark$, threadId);
    const client = get(apiClient$)(chatThreadMarkReadContract);
    const [result] = await Promise.allSettled([
      accept(
        client.markRead({
          params: { id: threadId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      ),
    ]);
    if (signal.aborted) {
      if (mark) {
        set(settleReadMark$, threadId, mark, null);
      }
      signal.throwIfAborted();
    }
    if (mark) {
      set(
        settleReadMark$,
        threadId,
        mark,
        result.status === "fulfilled" ? result.value.body.lastReadAt : null,
      );
    }
    if (result.status === "rejected") {
      throw result.reason;
    }
    return result.value.body.lastReadAt;
  },
);
