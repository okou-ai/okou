import { threadActivityChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/client/chat-thread-activity-summary";
import { isChatRunTerminalEventType } from "@okouai/api-contracts/contracts/chat-events";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { LiveRunDiagnostics } from "@okouai/api-contracts/validators/run-diagnostics";
import type { ArtifactCatalogViewSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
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
import { createLiveDiagnostics } from "../agent-context.ts";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { computers$ } from "../computer-signals.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

export function createRunActivitySync(
  chatEvents: Pick<
    ChatEventSignals,
    "liveRunId$" | "activeRunId$" | "threadId" | "chatEvents$"
  >,
) {
  // null outside the lifetime of a thread with the feature enabled. The pane
  // width only decides in CSS whether the panel is shown.
  const visible$ = state<boolean | null>(null);
  const activityRunId$ = computed((get) => {
    return get(visible$) ? get(chatEvents.activeRunId$) : null;
  });
  const saved = createSavedActivity(chatEvents, visible$);
  const currentActivity$ = computed(async (get) => {
    const activeId = get(activityRunId$);
    if (!activeId) {
      return;
    }
    const row = await get(saved.activity$);
    return row?.runId === activeId ? (row.activity ?? undefined) : undefined;
  });
  const diagnostics = createLiveDiagnostics(
    chatEvents.liveRunId$,
    currentActivity$,
  );
  const syncRun$ = command(({ get, set }, includesTail: boolean) => {
    set(diagnostics.syncRows$, get(activityRunId$), includesTail);
  });
  return { diagnostics, visible$, syncRun$, saved };
}

function createActivityConnectors(
  panel$: Computed<Promise<LiveRunDiagnostics["panel"]>>,
) {
  // Keep one lookup per observed slug for the lifetime of this Run.
  const builtins = new Map<
    string,
    ReturnType<typeof connectorCatalogItemBySlug>
  >();
  return computed(async (get) => {
    const ids = (await get(panel$))?.connectors ?? [];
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
  syncVisibleRows$: Command<void, []>,
  refresh$: Command<void, []>,
) {
  const syncVisibility$ = command(({ get, set }) => {
    const visible = !document.hidden;
    if (visible !== get(visible$)) {
      set(visible$, visible);
      set(syncVisibleRows$);
    }
  });
  return command(async ({ get, set }, signal: AbortSignal) => {
    const flags = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!flags[FeatureSwitchKey.ChatRunActivity]) {
      return;
    }
    set(
      setAblyInvalidationLoop$,
      {
        topic: threadActivityChangedEvent(threadId),
        invalidations: [refresh$],
      },
      signal,
    );
    signal.addEventListener(
      "abort",
      () => {
        set(visible$, null);
      },
      { once: true },
    );
    document.addEventListener(
      "visibilitychange",
      () => {
        set(syncVisibility$);
      },
      { signal },
    );
    set(syncVisibility$);
  });
}

export function createRunActivity(
  events: Pick<ChatEventSignals, "threadId" | "chatEvents$">,
  {
    diagnostics,
    saved: store,
    resourceCatalog,
    visible$,
    syncVisibleRows$,
  }: {
    diagnostics: ReturnType<typeof createLiveDiagnostics>;
    saved: ReturnType<typeof createSavedActivity>;
    resourceCatalog: ArtifactCatalogViewSignals;
    visible$: State<boolean | null>;
    syncVisibleRows$: Command<void, []>;
  },
) {
  const setup$ = createActivitySetup(
    events.threadId,
    visible$,
    syncVisibleRows$,
    store.refresh$,
  );
  const hasLiveActivity$ = computed((get) => {
    const frame = get(diagnostics.frame$);
    if (!frame || frame instanceof Promise) {
      return false;
    }
    return Boolean(
      frame.subagents?.length ||
      frame.panel?.connectors.length ||
      frame.panel?.connections.length,
    );
  });
  const current$ = computed(async (get) => {
    if (!get(visible$)) {
      return null;
    }
    const activeId = get(diagnostics.activityRunId$);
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
    const frame$ = computed<LiveRunDiagnostics | null>((get) => {
      if (historical) {
        return saved;
      }
      const frame = get(diagnostics.frame$);
      if (!frame || frame instanceof Promise) {
        return saved;
      }
      const panel = frame.panel
        ? {
            tasks: saved?.panel.tasks ?? [],
            connectors: frame.panel.connectors,
            connections: frame.panel.connections,
          }
        : saved?.panel;
      return {
        panel,
        plan: saved?.plan,
        subagents: frame.subagents ?? saved?.subagents,
      };
    });
    const panel$ = computed(async (get) => {
      return (await get(frame$))?.panel;
    });
    const connectors$ = createActivityConnectors(panel$);
    const devices$ = computed(async (get) => {
      const ids = (await get(panel$))?.connections;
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
    // The thread catalog has timestamps but no run id. Show only changes
    // since the active prompt, never the whole catalog on a partial window.
    const startedAt$ = computed((get) => {
      const first = get(events.chatEvents$).find((event) => {
        return event.runId === runId || event.id === runId;
      });
      return first ? Date.parse(first.createdAt) : null;
    });
    const files$ = computed(async (get) => {
      const start = get(startedAt$);
      if (start === null) {
        return [];
      }
      const { artifacts } = await get(resourceCatalog.catalog$);
      return artifacts.filter((artifact) => {
        return (
          artifact.kind !== "shared-thread" &&
          Date.parse(artifact.updatedAt) >= start &&
          (!historical?.completedAt ||
            Date.parse(artifact.updatedAt) <=
              Date.parse(historical.completedAt))
        );
      });
    });
    return {
      runId,
      historical: historical !== null,
      panel$,
      connectors$,
      devices$,
      files$,
      frame$,
    };
  });
  return { setup$, current$ };
}
