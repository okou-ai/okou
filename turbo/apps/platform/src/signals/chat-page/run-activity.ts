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
import { waitForBrowserPaint } from "../utils.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

// Preserve the 900px transcript and composer, with a 320px rail and
// 32px clearance on each side. Measure the pane, not the browser window.
const MIN_WIDTH = 1604;

export function createRunActivitySync(
  chatEvents: Pick<ChatEventSignals, "liveRunId$" | "activeRunId$">,
) {
  const diagnostics = createLiveDiagnostics(chatEvents.liveRunId$);
  // null outside the lifetime of a thread with the feature enabled.
  const wide$ = state<boolean | null>(null);
  const activityRunId$ = computed((get) => {
    return get(wide$) ? get(chatEvents.activeRunId$) : null;
  });
  const syncRun$ = command(({ get, set }, includesTail: boolean) => {
    set(diagnostics.syncRows$, get(activityRunId$), includesTail);
  });
  return { diagnostics, wide$, syncRun$ };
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

export function createRunActivity(
  events: Pick<ChatEventSignals, "chatEvents$">,
  {
    diagnostics,
    resourceCatalog,
    containerEl$,
    wide$,
    syncVisibleRows$,
  }: {
    diagnostics: ReturnType<typeof createLiveDiagnostics>;
    resourceCatalog: ArtifactCatalogViewSignals;
    containerEl$: Computed<HTMLElement | null>;
    wide$: State<boolean | null>;
    syncVisibleRows$: Command<void, []>;
  },
) {
  const syncLayout$ = command(({ get, set }) => {
    const previous = get(wide$);
    if (previous === null) {
      return;
    }
    const width = get(containerEl$)?.clientWidth ?? 0;
    const wide = !document.hidden && width >= MIN_WIDTH;
    if (wide !== previous) {
      set(wide$, wide);
      set(syncVisibleRows$);
    }
  });
  const setup$ = command(async ({ get, set }, signal: AbortSignal) => {
    const flags = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!flags[FeatureSwitchKey.ChatRunActivity]) {
      return;
    }
    set(wide$, false);
    signal.addEventListener(
      "abort",
      () => {
        set(wide$, null);
      },
      { once: true },
    );
    document.addEventListener(
      "visibilitychange",
      () => {
        set(syncLayout$);
      },
      { signal },
    );
    if (!get(containerEl$)) {
      await waitForBrowserPaint(signal);
      signal.throwIfAborted();
    }
    set(syncLayout$);
  });
  const current$ = computed((get) => {
    const runId = get(diagnostics.activityRunId$);
    if (!runId) {
      return null;
    }
    const panel$ = computed(async (get) => {
      return (await get(diagnostics.frame$))?.panel;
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
          Date.parse(artifact.updatedAt) >= start
        );
      });
    });
    return {
      runId,
      panel$,
      connectors$,
      devices$,
      files$,
      frame$: diagnostics.frame$,
    };
  });
  return { setup$, syncLayout$, current$ };
}
