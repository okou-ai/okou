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
    // Only this request can release its provisional cursor. A newer read
    // or explicit unread can replace it while the request is in flight.
    let cursor: string | null = null;
    using _read = {
      [Symbol.dispose]() {
        if (mark) {
          set(settleReadMark$, threadId, mark, cursor);
        }
      },
    };
    const result = await accept(
      client.markRead({
        params: { id: threadId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    cursor = result.body.lastReadAt;
    return cursor;
  },
);
