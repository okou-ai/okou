import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { v5 as uuidv5 } from "uuid";

/** Immutable so rebuilding the same logical archive always yields the same IDs. */
const DUPLICATE_EVENT_ID_NAMESPACE = "46842b1d-a596-47fb-86b3-4f51962751c7";

export interface DuplicateEventIdNormalizationStats {
  readonly conflictingEventIds: number;
  readonly remappedEventIds: number;
  readonly remappedEventReferences: number;
}

export const NO_DUPLICATE_EVENT_ID_NORMALIZATION = {
  conflictingEventIds: 0,
  remappedEventIds: 0,
  remappedEventReferences: 0,
} as const satisfies DuplicateEventIdNormalizationStats;

/** The newest occurrence keeps the original ID, so a conflict requires replay. */
export function createArchiveIdNormalizer(chatThreadId: string) {
  const newestSeqById = new Map<string, number>();
  const duplicateEventIds = new Set<string>();
  const priorRemaps = new Map<string, string>();
  let remappedEventIds = 0;
  let remappedEventReferences = 0;

  function observe(row: ChatEventRow) {
    if (newestSeqById.has(row.id)) {
      duplicateEventIds.add(row.id);
    }
    newestSeqById.set(row.id, row.seqId);
  }

  function normalize(row: ChatEventRow): ChatEventRow {
    // Resolve first so a self-reference still targets the preceding occurrence.
    const revokesEventId =
      row.revokesEventId === null
        ? null
        : (priorRemaps.get(row.revokesEventId) ?? row.revokesEventId);
    if (revokesEventId !== row.revokesEventId) {
      remappedEventReferences++;
    }
    let id = row.id;
    if (duplicateEventIds.has(row.id)) {
      if (newestSeqById.get(row.id) === row.seqId) {
        priorRemaps.delete(row.id);
      } else {
        id = uuidv5(
          `${chatThreadId}:${row.seqId.toString()}:${row.id}`,
          DUPLICATE_EVENT_ID_NAMESPACE,
        );
        priorRemaps.set(row.id, id);
        remappedEventIds++;
      }
    }
    return { ...row, id, revokesEventId };
  }

  return {
    observe,
    normalize,
    stats(): DuplicateEventIdNormalizationStats {
      return {
        conflictingEventIds: duplicateEventIds.size,
        remappedEventIds,
        remappedEventReferences,
      };
    },
  };
}
