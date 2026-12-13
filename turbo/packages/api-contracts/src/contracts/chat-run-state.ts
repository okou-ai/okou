import {
  isChatInputEventType,
  isChatRunTerminalEventType,
  revokedChatEventIds,
  terminatedChatRunIds,
  type ChatEventType,
} from "./chat-events";

/** The canonical event facts used by both persisted and optimistic run indicators. */
interface ChatRunEvent {
  readonly id: string;
  readonly eventType: ChatEventType;
  readonly runId?: string;
  readonly revokesEventId?: string;
  readonly interruptsRunId?: string;
}

// "running" means a run is live or a sent prompt is still optimistic; "queued"
// means the server holds input without a run.
export type RunIndicatorState = "running" | "queued" | null;

function clearsRunlessIndicator(type: ChatEventType): boolean {
  return (
    type === "output.message" ||
    type === "output.error" ||
    isChatRunTerminalEventType(type)
  );
}

function indicator(running: boolean, queued: boolean): RunIndicatorState {
  return running ? "running" : queued ? "queued" : null;
}

/**
 * Project one event list. Server queue state uses persisted rows only. A panel
 * with optimistic rows uses its own projection for sending and subscriptions.
 */
export function projectChatRuns(events: readonly ChatRunEvent[]) {
  const revokedEventIds = revokedChatEventIds(events);
  const terminated = terminatedChatRunIds(events);
  const consumed = new Set<string>();
  const live = new Set<string>();
  const starts = new Map<string, number>();
  let latestRunId: string | null = null;
  let latestLiveStart = -1;
  let running = false;
  let queued = false;

  for (const event of events) {
    const { runId, eventType } = event;
    // Browser control follows the first consumed input, even after replacement.
    if (
      runId !== undefined &&
      isChatInputEventType(eventType) &&
      !consumed.has(runId)
    ) {
      consumed.add(runId);
      latestRunId = runId;
    }
    if (eventType === "usage.recorded" || revokedEventIds.has(event.id)) {
      continue;
    }
    if (runId === undefined) {
      if (eventType === "input.prompt" || eventType === "input.automation") {
        queued = true;
      } else if (clearsRunlessIndicator(eventType)) {
        running = false;
      }
      continue;
    }

    // A delayed terminal can only yield to a live Run that started later.
    // Steering the same Run must not advance its first visible start.
    const active = !terminated.has(runId);
    if (
      (eventType === "input.prompt" || eventType === "input.rejected") &&
      !starts.has(runId)
    ) {
      starts.set(runId, starts.size);
      if (active) {
        latestLiveStart = starts.size - 1;
      }
    }
    if (active) {
      live.add(runId);
      running = true;
    } else if (isChatRunTerminalEventType(eventType)) {
      const start = starts.get(runId);
      running = start !== undefined && latestLiveStart > start;
    }
  }
  return {
    state: indicator(running, queued),
    revokedEventIds,
    // Interruption and model selection depend on first non-revoked appearance.
    liveRunIds: [...live],
    latestRunId,
    latestLiveRunId:
      latestRunId !== null && !terminated.has(latestRunId) ? latestRunId : null,
  };
}
