import { threadActivityChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/client/chat-thread-activity-summary";
import { isChatRunTerminalEventType } from "@okouai/api-contracts/contracts/chat-events";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { RunActivity } from "@okouai/api-contracts/validators/run-diagnostics";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { createAgentStream } from "../agent-context.ts";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { computers$ } from "../computer-signals.ts";
import type { ThinkingIndicators } from "./chat-panel-signals.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

export function createAgentActivity(
  chatEvents: Pick<
    ChatEventSignals,
    "liveRunId$" | "activeRunId$" | "threadId" | "chatEvents$"
  >,
  summary$: Computed<Promise<ThinkingIndicators | null>>,
) {
  // null outside the lifetime of a thread with the feature enabled. The pane
  // width only decides in CSS whether the panel is shown.
  const visible$ = state<boolean | null>(null);
  const activityRunId$ = computed((get) => {
    return get(visible$) ? get(chatEvents.activeRunId$) : null;
  });
  const saved = createSavedActivity(chatEvents, visible$);
  const plan$ = computed(async (get) => {
    const activeId = get(activityRunId$);
    if (!activeId) {
      return;
    }
    const row = await get(saved.activity$);
    return row?.runId === activeId ? row.activity?.panel.tasks : undefined;
  });
  const stream = createAgentStream(
    chatEvents.liveRunId$,
    activityRunId$,
    visible$,
  );
  const setup$ = createActivitySetup(
    chatEvents.threadId,
    visible$,
    saved.refresh$,
    stream.subscribe$,
  );
  const current$ = createActivityPanel(visible$, activityRunId$, saved, stream);
  const usage$ = computed((get) => {
    const frame = get(stream.frame$);
    return frame?.liveRates
      ? { rates: frame.liveRates, usage: frame.usage, context: frame.context }
      : undefined;
  });
  const subagents$ = computed((get) => {
    return get(stream.frame$)?.subagents;
  });
  return {
    setup$,
    summary$,
    current$,
    plan$,
    usage$,
    subagents$,
    liveRunId$: chatEvents.liveRunId$,
    sync$: stream.syncRows$,
    openChange$: stream.openChange$,
  };
}

function createActivityConnectors(
  panel$: Computed<RunActivity["panel"] | undefined>,
) {
  // Keep one lookup per observed slug for the lifetime of this Run.
  const builtins = new Map<
    string,
    ReturnType<typeof connectorCatalogItemBySlug>
  >();
  return computed(async (get) => {
    const ids = get(panel$)?.connectors ?? [];
    const targets = [...new Set(ids)].map(async (id) => {
      if (id.startsWith("custom:")) {
        const customId = id.slice("custom:".length);
        const item = (await get(customConnectors$)).find((candidate) => {
          return candidate.id === customId;
        });
        return (
          item && {
            id,
            customId,
            label: item.displayName,
            iconDataUrl: item.iconDataUrl,
          }
        );
      }
      const slug = connectorSlugSchema.safeParse(id);
      if (!slug.success) {
        return;
      }
      const item$ = builtins.get(id) ?? connectorCatalogItemBySlug(slug.data);
      builtins.set(id, item$);
      const item = await get(item$);
      return item && { id, label: item.label, icon: item.icon };
    });
    return (await Promise.all(targets)).filter((item) => {
      return item !== null && item !== undefined;
    });
  });
}

function createSavedActivity(
  events: Pick<ChatEventSignals, "threadId" | "chatEvents$">,
  visible$: State<boolean | null>,
) {
  const version$ = state(0);
  const refresh$ = command(({ set }) => {
    set(version$, (version) => {
      return version + 1;
    });
  });
  // Ably catch-up updates the transcript. Reload once per terminal event,
  // including after reconnect, without fetching on every streaming message.
  const terminalId$ = computed((get) => {
    const rows = get(events.chatEvents$);
    for (let i = rows.length - 1; i >= 0; i--) {
      const event = rows[i]!;
      if (
        event.seqId !== undefined &&
        isChatRunTerminalEventType(event.eventType)
      ) {
        return event.id;
      }
    }
    return undefined;
  });
  const activity$ = computed(async (get) => {
    if (!get(visible$)) {
      return null;
    }
    get(version$);
    get(terminalId$);
    const response = await accept(
      get(apiClient$)(chatThreadActivitySummaryContract).readActivity({
        params: { id: events.threadId },
      }),
      [200],
      undefined,
      { showErrorToast: false },
    );
    return response.body;
  });
  return { activity$, refresh$ };
}

function createActivitySetup(
  threadId: string,
  visible$: State<boolean | null>,
  refresh$: Command<void, []>,
  subscribe$: Command<Promise<void>, [AbortSignal]>,
) {
  return command(
    async (
      { get, set },
      syncVisibleRows$: Command<void, []>,
      signal: AbortSignal,
    ) => {
      const flags = await get(featureSwitches$);
      signal.throwIfAborted();
      if (flags[FeatureSwitchKey.ChatRunActivity]) {
        set(
          setAblyInvalidationLoop$,
          {
            topic: threadActivityChangedEvent(threadId),
            invalidations: [refresh$],
          },
          signal,
        );
        const syncVisibility = () => {
          set(visible$, !document.hidden);
          set(syncVisibleRows$);
        };
        signal.addEventListener(
          "abort",
          () => {
            set(visible$, null);
          },
          { once: true },
        );
        document.addEventListener("visibilitychange", syncVisibility, {
          signal,
        });
        syncVisibility();
      }
      window.addEventListener(
        "online",
        () => {
          set(syncVisibleRows$);
        },
        { signal },
      );
      await set(subscribe$, signal);
    },
  );
}

function createActivityPanel(
  visible$: State<boolean | null>,
  activityRunId$: Computed<string | null>,
  store: ReturnType<typeof createSavedActivity>,
  stream: ReturnType<typeof createAgentStream>,
) {
  const hasLiveActivity$ = computed((get) => {
    const frame = get(stream.frame$);
    if (!frame) {
      return false;
    }
    return Boolean(
      frame.subagents?.length ||
      frame.panel?.connectors.length ||
      frame.panel?.connections.length,
    );
  });
  return computed(async (get) => {
    if (!get(visible$)) {
      return null;
    }
    const activeId = get(activityRunId$);
    const row = await get(store.activity$);
    // Keep the previous completed panel until the new run has visible content.
    const historical =
      row?.completedAt &&
      (!activeId || (activeId !== row.runId && !get(hasLiveActivity$)))
        ? row
        : null;
    const runId = historical?.runId ?? activeId;
    if (!runId) {
      return null;
    }
    const saved = row?.runId === runId ? row.activity : null;
    const frame$ = computed<Partial<RunActivity> | null>((get) => {
      if (historical || get(activityRunId$) !== runId) {
        return saved;
      }
      const frame = get(stream.frame$);
      if (!frame) {
        return saved;
      }
      const panel = frame.panel
        ? {
            tasks: saved?.panel.tasks ?? [],
            ...frame.panel,
          }
        : saved?.panel;
      return {
        panel,
        subagents: frame.subagents ?? saved?.subagents,
      };
    });
    const panel$ = computed((get) => {
      return get(frame$)?.panel;
    });
    const connectors$ = createActivityConnectors(panel$);
    const devices$ = computed(async (get) => {
      const ids = get(panel$)?.connections;
      if (!ids?.length) {
        return [];
      }
      const computers = await get(computers$);
      return (await get(remoteDeviceDirectory$)).flatMap((device) => {
        const desktop = device.connections.find((c) => {
          return c.kind === "desktop" && ids.includes(c.id);
        });
        const computer = desktop && computers.get(desktop.id);
        return computer ? [computer] : [];
      });
    });
    return {
      runId,
      panel$,
      connectors$,
      devices$,
      frame$,
    };
  });
}
