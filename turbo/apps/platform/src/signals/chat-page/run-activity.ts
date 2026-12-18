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
  chatEvents: Pick<ChatEventSignals, "liveRunId$" | "activeRunId$">,
) {
  const diagnostics = createLiveDiagnostics(chatEvents.liveRunId$);
  // null outside the lifetime of a thread with the feature enabled. The pane
  // width only decides in CSS whether the panel is shown.
  const visible$ = state<boolean | null>(null);
  const activityRunId$ = computed((get) => {
    return get(visible$) ? get(chatEvents.activeRunId$) : null;
  });
  const syncRun$ = command(({ get, set }, includesTail: boolean) => {
    set(diagnostics.syncRows$, get(activityRunId$), includesTail);
  });
  return { diagnostics, visible$, syncRun$ };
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
) {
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
  return computed(async (get) => {
    get(terminalId$);
    const response = await accept(
      get(apiClient$)(chatThreadActivitySummaryContract).readActivity({
        params: { id: events.threadId },
      }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200 ? response.body : null;
  });
}

export function createRunActivity(
  events: Pick<ChatEventSignals, "threadId" | "chatEvents$">,
  {
    diagnostics,
    resourceCatalog,
    visible$,
    syncVisibleRows$,
  }: {
    diagnostics: ReturnType<typeof createLiveDiagnostics>;
    resourceCatalog: ArtifactCatalogViewSignals;
    visible$: State<boolean | null>;
    syncVisibleRows$: Command<void, []>;
  },
) {
  const syncVisibility$ = command(({ get, set }) => {
    const visible = !document.hidden;
    if (visible !== get(visible$)) {
      set(visible$, visible);
      set(syncVisibleRows$);
    }
  });
  const setup$ = command(async ({ get, set }, signal: AbortSignal) => {
    const flags = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!flags[FeatureSwitchKey.ChatRunActivity]) {
      return;
    }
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
  const saved$ = createSavedActivity(events);
  const hasLiveActivity$ = computed((get) => {
    const frame = get(diagnostics.frame$);
    if (!frame || frame instanceof Promise) {
      return false;
    }
    return Boolean(
      frame.plan?.steps.length ||
      frame.subagents?.length ||
      frame.panel?.tasks.length ||
      frame.panel?.connectors.length ||
      frame.panel?.connections.length,
    );
  });
  const current$ = computed(async (get) => {
    if (!get(visible$)) {
      return null;
    }
    const activeId = get(diagnostics.activityRunId$);
    const saved = activeId && get(hasLiveActivity$) ? null : await get(saved$);
    const runId = saved?.runId ?? activeId;
    if (!runId) {
      return null;
    }
    const frame$ = saved
      ? computed(() => {
          return saved.activity;
        })
      : diagnostics.frame$;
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
          (!saved ||
            Date.parse(artifact.updatedAt) <= Date.parse(saved.completedAt))
        );
      });
    });
    return {
      runId,
      panel$,
      connectors$,
      devices$,
      files$,
      frame$,
    };
  });
  return { setup$, current$ };
}
