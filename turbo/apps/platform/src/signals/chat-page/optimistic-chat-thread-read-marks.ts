import { command, computed, state } from "ccstate";

import { now } from "../../lib/time.ts";

/**
 * Local optimistic mark-read timestamps. A thread in the server indicators
 * stays hidden while the local mark is newer than its `unreadAt`.
 */
interface ReadMark {
  readonly at: number;
  readonly confirmed: boolean;
}

const MAX_READ_MARKS = 256;
const internalOptimisticReadMarks$ = state<ReadonlyMap<string, ReadMark>>(
  new Map(),
);

export const optimisticReadMarks$ = computed((get) => {
  return get(internalOptimisticReadMarks$);
});

export const recordOptimisticReadMark$ = command(
  ({ get, set }, threadId: string, cursor?: number) => {
    const existing = get(internalOptimisticReadMarks$);
    const previous = existing.get(threadId);
    const markedAt = cursor ?? now();
    if (
      previous &&
      (previous.at > markedAt ||
        (previous.at === markedAt && previous.confirmed))
    ) {
      return;
    }
    const next = new Map(existing);
    const mark = { at: markedAt, confirmed: cursor !== undefined };
    next.delete(threadId);
    next.set(threadId, mark);
    if (next.size > MAX_READ_MARKS) {
      const oldest = next.keys().next();
      if (!oldest.done) {
        next.delete(oldest.value);
      }
    }
    set(internalOptimisticReadMarks$, next);
    return mark;
  },
);

export const clearOptimisticReadMark$ = command(
  ({ get, set }, threadId: string) => {
    const marks = get(internalOptimisticReadMarks$);
    if (!marks.has(threadId)) {
      return;
    }
    const next = new Map(marks);
    next.delete(threadId);
    set(internalOptimisticReadMarks$, next);
  },
);

// A later local read, explicit unread or server cursor owns its own outcome.
export const settleReadMark$ = command(
  ({ get, set }, threadId: string, mark: ReadMark, cursor: string | null) => {
    const marks = get(internalOptimisticReadMarks$);
    if (marks.get(threadId) !== mark) {
      return;
    }
    if (!cursor) {
      set(clearOptimisticReadMark$, threadId);
      return;
    }
    const next = new Map(marks);
    next.set(threadId, { at: Date.parse(cursor), confirmed: true });
    set(internalOptimisticReadMarks$, next);
  },
);

export const reconcileReadMarks$ = command(
  (
    { get, set },
    before: ReadonlyMap<string, ReadMark>,
    unread: Readonly<Record<string, string>>,
  ) => {
    const current = get(internalOptimisticReadMarks$);
    const next = new Map(current);
    for (const [id, mark] of before) {
      const at = unread[id];
      if (
        mark.confirmed &&
        current.get(id) === mark &&
        (!at || Date.parse(at) > mark.at)
      ) {
        next.delete(id);
      }
    }
    if (next.size !== current.size) {
      set(internalOptimisticReadMarks$, next);
    }
  },
);
