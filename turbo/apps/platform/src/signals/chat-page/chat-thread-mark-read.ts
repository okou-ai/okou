import { command } from "ccstate";
import { chatThreadMarkReadContract } from "@okouai/api-contracts/client/chat-threads";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  optimisticReadMarks$,
  recordOptimisticReadMark$,
  settleReadMark$,
} from "./optimistic-chat-thread-read-marks.ts";

interface MarkReadArgs {
  readonly threadId: string;
  readonly through?: { readonly id: string; readonly createdAt: string };
}

export const markChatThreadRead$ = command(
  async (
    { get, set },
    { threadId, through }: MarkReadArgs,
    signal: AbortSignal,
  ): Promise<string | null> => {
    signal.throwIfAborted();
    // Bound the provisional dot update to the same event as the request.
    const cursorAt = through && Date.parse(through.createdAt);
    const previous = get(optimisticReadMarks$).get(threadId);
    if (cursorAt !== undefined && previous && previous.at >= cursorAt) {
      return null;
    }
    const mark = set(
      recordOptimisticReadMark$,
      threadId,
      cursorAt === undefined ? undefined : { at: cursorAt, confirmed: false },
    );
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
        query: through ? { throughEventId: through.id } : {},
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
