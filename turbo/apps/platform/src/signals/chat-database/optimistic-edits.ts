import { command, computed, state, type Computed } from "ccstate";

/**
 * A receipt also settles older edits to the same field. Creation, deletion
 * and activity only settle by ID. Keep the original writes (and their
 * confirmation promises) until the source commits its catch-up.
 */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.edits$
export function createOptimisticEdits<T extends { readonly id: string }>(
  persistedIds$: Computed<ReadonlySet<string>>,
  field: (edit: T) => string | null,
) {
  const edits$ = state<readonly T[]>([]);
  const pending$ = computed((get) => {
    const edits = get(edits$);
    if (!edits.length) {
      return edits;
    }
    const receipts = get(persistedIds$);
    const settled = new Set<string>();
    const pending: T[] = [];
    for (let i = edits.length - 1; i >= 0; i--) {
      const edit = edits[i]!;
      const key = field(edit);
      if (receipts.has(edit.id)) {
        if (key !== null) {
          settled.add(key);
        }
      } else if (key === null || !settled.has(key)) {
        pending.push(edit);
      }
    }
    return pending.length === edits.length ? edits : pending.reverse();
  });
  const reconcile$ = command(({ get, set }) => {
    set(edits$, get(pending$));
  });
  return { edits$, pending$, reconcile$ };
}
