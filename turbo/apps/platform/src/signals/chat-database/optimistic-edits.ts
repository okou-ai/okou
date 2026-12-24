import { command, computed, state, type Computed } from "ccstate";

/**
 * A receipt also settles older edits to the same field. Creation, deletion
 * and activity only settle by ID. Keep the original writes (and their
 * confirmation promises) until the source commits its catch-up.
 */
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
  const append$ = command(({ set }, edit: T) => {
    set(edits$, (edits) => {
      return [...edits, edit];
    });
  });
  const confirm$ = command(({ get, set }, confirmed: T) => {
    const edits = get(edits$);
    const index = edits.findIndex((edit) => {
      return edit.id === confirmed.id;
    });
    // The event stream may have reconciled this edit before its HTTP response.
    if (index !== -1) {
      const next = edits.slice();
      next[index] = confirmed;
      set(edits$, next);
    }
  });
  const reconcile$ = command(
    ({ get, set }, settled?: (edit: T) => boolean) => {
      const pending = get(pending$);
      const remaining = settled
        ? pending.filter((edit) => {
            return !settled(edit);
          })
        : pending;
      set(edits$, remaining.length === pending.length ? pending : remaining);
    },
  );
  return {
    edits$: computed((get) => {
      return get(edits$);
    }),
    pending$,
    append$,
    confirm$,
    reconcile$,
  };
}
