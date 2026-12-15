import { dequal } from "dequal/lite";
import { equalArrays } from "../../lib/equality.ts";
import type {
  MetadataEvent,
  MetadataEventResult,
  MetadataSnapshot,
} from "../external/idb-metadata-event-store.ts";

type MetadataStream = MetadataEventResult<MetadataSnapshot, MetadataEvent>;

// Another tab may have replaced the IndexedDB snapshot or appended events
// even when this catch-up fetched no rows. Compare the immutable event IDs in
// stream order, and only inspect snapshot contents when the cursors match.
export function sameMetadataEvents(
  current: MetadataStream | null,
  next: MetadataStream,
): boolean {
  return (
    current !== null &&
    current.snapshot?.latestSeqId === next.snapshot?.latestSeqId &&
    current.snapshot?.latestEventId === next.snapshot?.latestEventId &&
    equalArrays(current.events, next.events, (a, b) => {
      return a.seqId === b.seqId && a.id === b.id;
    }) &&
    dequal(current.snapshot, next.snapshot)
  );
}
