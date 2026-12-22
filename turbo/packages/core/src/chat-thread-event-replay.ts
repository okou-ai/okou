import type {
  ChatThreadSnapshotProjection,
  ChatThreadEvent,
  ChatThreadWorkspace,
} from "@okouai/api-contracts/contracts/chat-threads";
import { withModelReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";

type WithoutSequence<T> = T extends unknown ? Omit<T, "seqId"> : never;
export type ReplayChatThreadEvent = WithoutSequence<ChatThreadEvent>;

export interface EventDrivenChatThread extends Omit<
  ChatThreadSnapshotProjection,
  "computerUseHostId" | "cloudBrowserEnabled" | "workspace"
> {
  readonly projectId: string | null;
  readonly sortAt: string;
  readonly archived: boolean;
  readonly muted: boolean;
  readonly hidden: boolean;
  readonly workspace: ChatThreadWorkspace | null;
  readonly modelSettings: ModelSettings;
}

function compareThreadOrder(
  left: EventDrivenChatThread,
  right: EventDrivenChatThread,
): number {
  const leftPinned = left.pinnedAt !== null;
  const rightPinned = right.pinnedAt !== null;
  if (leftPinned !== rightPinned) {
    return leftPinned ? -1 : 1;
  }
  const sortCompare = right.sortAt.localeCompare(left.sortAt);
  if (sortCompare !== 0) {
    return sortCompare;
  }
  return right.id.localeCompare(left.id);
}

/**
 * Updates that can arrive before the `created` event they belong to. They are
 * queued and replayed once the thread exists; every other kind is dropped.
 */
function isDeferrableUpdate(event: ReplayChatThreadEvent): boolean {
  return (
    event.kind === "model_selection_updated" ||
    event.kind === "service_tier_updated" ||
    event.kind === "project_updated" ||
    (event.kind === "sort_touched" && event.workspace !== undefined)
  );
}

/**
 * Fields an event writes onto an existing thread, or null for `sort_touched`,
 * which moves the thread without counting as an update.
 */
function updatedThreadFields(
  event: ReplayChatThreadEvent,
  thread: EventDrivenChatThread,
): Partial<EventDrivenChatThread> | null {
  if (event.kind === "project_updated") {
    return { projectId: event.projectId };
  }
  if (event.kind === "renamed") {
    return { title: event.title, renamedAt: event.createdAt };
  }
  if (event.kind === "pinned") {
    return { pinnedAt: event.createdAt, pinOrder: event.pinOrder ?? null };
  }
  if (event.kind === "unpinned") {
    return { pinnedAt: null, pinOrder: null };
  }
  if (event.kind === "archived") {
    return { archived: true };
  }
  if (event.kind === "unarchived") {
    return { archived: false };
  }
  if (event.kind === "model_selection_updated") {
    return {
      selectedModel: event.selectedModel,
      ...(event.modelSettingsPatch === undefined
        ? {}
        : {
            modelSettings: withModelReasoningEffort(
              thread.modelSettings,
              event.modelSettingsPatch,
            ),
          }),
    };
  }
  if (event.kind === "service_tier_updated") {
    return { serviceTier: event.serviceTier };
  }
  return null;
}

function metadataTouchFields(
  event: ReplayChatThreadEvent,
  thread: EventDrivenChatThread,
): Partial<EventDrivenChatThread> | null {
  if (event.kind !== "sort_touched") {
    return null;
  }
  if (event.workspace !== undefined) {
    return { workspace: event.workspace };
  }
  if (event.hidden !== undefined) {
    return {};
  }
  if (event.hasDraft !== undefined) {
    return { hasDraft: event.hasDraft };
  }
  if (event.muted !== undefined) {
    return { muted: event.muted };
  }
  if (event.pinOrder != null) {
    return thread.pinnedAt !== null ? { pinOrder: event.pinOrder } : {};
  }
  return null;
}

function applyEvent(
  threads: Map<string, EventDrivenChatThread>,
  event: ReplayChatThreadEvent,
  pendingThreadUpdates: Map<string, ReplayChatThreadEvent[]>,
) {
  // Older streams can carry a visibility policy event for a formerly visible
  // row. A hidden thread has no sidebar state, even across a snapshot boundary.
  if (event.hidden === true || event.kind === "deleted") {
    threads.delete(event.chatThreadId);
    pendingThreadUpdates.delete(event.chatThreadId);
    return;
  }

  if (event.kind === "created") {
    threads.set(event.chatThreadId, {
      id: event.chatThreadId,
      projectId: event.projectId ?? null,
      title: event.title,
      sortAt: event.createdAt,
      createdAt: event.createdAt,
      updatedAt: event.createdAt,
      pinnedAt: null,
      archived: false,
      hidden: false,
      muted: false,
      hasDraft: false,
      renamedAt: null,
      selectedModel: event.selectedModel,
      modelSettings: event.modelSettings ?? {},
      serviceTier: event.serviceTier,
      workspace: event.workspace ?? null,
    });
    const pendingUpdates = pendingThreadUpdates.get(event.chatThreadId) ?? [];
    pendingThreadUpdates.delete(event.chatThreadId);
    for (const pendingUpdate of pendingUpdates) {
      if (pendingUpdate.createdAt.localeCompare(event.createdAt) >= 0) {
        applyEvent(threads, pendingUpdate, pendingThreadUpdates);
      }
    }
    return;
  }

  if (event.kind === "computer_use_host_updated") {
    return;
  }

  const thread = threads.get(event.chatThreadId);
  if (!thread) {
    if (isDeferrableUpdate(event)) {
      const pendingUpdates = pendingThreadUpdates.get(event.chatThreadId) ?? [];
      pendingUpdates.push(event);
      pendingThreadUpdates.set(event.chatThreadId, pendingUpdates);
    }
    return;
  }

  // Additive metadata payloads keep old readers able to parse the stream.
  // Mute and manual pin moves do not change activity or metadata timestamps.
  const metadataFields = metadataTouchFields(event, thread);
  if (metadataFields !== null) {
    threads.set(event.chatThreadId, { ...thread, ...metadataFields });
    return;
  }

  const fields = updatedThreadFields(event, thread);
  if (fields === null) {
    threads.set(event.chatThreadId, {
      ...thread,
      sortAt: event.createdAt > thread.sortAt ? event.createdAt : thread.sortAt,
    });
    return;
  }

  threads.set(event.chatThreadId, {
    ...thread,
    ...fields,
    updatedAt: event.createdAt,
  });
}

type ReplayChatThreadSnapshot = Omit<
  ChatThreadSnapshotProjection,
  "computerUseHostId" | "cloudBrowserEnabled"
> &
  Partial<
    Pick<
      ChatThreadSnapshotProjection,
      "computerUseHostId" | "cloudBrowserEnabled"
    >
  >;

// SQL-built snapshots used UTC timestamps without a zone and up to six
// fractional digits. Compare them in the same format as API event times.
function utcMillis(value: string): string {
  if (value.length === 24 && value.endsWith("Z")) {
    return value;
  }
  const utc = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(value) ? value : value + "Z";
  return new Date(utc).toISOString();
}

/** Feed committed events in sequence order, then any local optimistic edits. */
export function createChatThreadReplay(
  snapshot: readonly ReplayChatThreadSnapshot[],
) {
  const threads = new Map<string, EventDrivenChatThread>();
  for (const thread of snapshot) {
    if (thread.hidden) {
      continue;
    }
    const {
      computerUseHostId: _ignoredHostId,
      cloudBrowserEnabled: _ignoredCloudBrowser,
      ...rest
    } = thread;
    threads.set(thread.id, {
      ...rest,
      projectId: thread.projectId ?? null,
      // Retained shared snapshots can omit mute; absence is the initial state.
      // Remove only after rewriting those snapshots and requiring the wire field.
      muted: thread.muted ?? false,
      hasDraft: thread.hasDraft ?? false,
      hidden: false,
      createdAt: utcMillis(thread.createdAt),
      updatedAt: utcMillis(thread.updatedAt),
      sortAt: utcMillis(thread.sortAt),
      pinnedAt: thread.pinnedAt === null ? null : utcMillis(thread.pinnedAt),
      renamedAt: thread.renamedAt === null ? null : utcMillis(thread.renamedAt),
      selectedModel: thread.selectedModel ?? null,
      modelSettings: thread.modelSettings ?? {},
      serviceTier: thread.serviceTier ?? null,
      workspace: thread.workspace ?? null,
    });
  }
  const pendingThreadUpdates = new Map<string, ReplayChatThreadEvent[]>();
  return {
    apply(event: ReplayChatThreadEvent) {
      const createdAt = utcMillis(event.createdAt);
      applyEvent(
        threads,
        createdAt === event.createdAt ? event : { ...event, createdAt },
        pendingThreadUpdates,
      );
    },
    finish() {
      return [...threads.values()].sort(compareThreadOrder);
    },
  };
}

export function replayChatThreadEvents(
  snapshot: readonly ReplayChatThreadSnapshot[],
  events: readonly ReplayChatThreadEvent[],
): EventDrivenChatThread[] {
  const replay = createChatThreadReplay(snapshot);
  for (const event of events) {
    replay.apply(event);
  }
  return replay.finish();
}
