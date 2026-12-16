import type { ArtifactCatalogViewSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { command, computed, state } from "ccstate";
import type { createLiveDiagnostics } from "../agent-context.ts";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { onRef } from "../utils.ts";
import { createActiveRunSubscription } from "./active-run-subscription.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";
import type { createThreadActivitySummarySignals } from "./thread-activity-summary.ts";

// Preserve the 900px transcript and composer, with a 320px rail and
// 32px clearance on each side. Measure the pane, not the browser window.
const MIN_WIDTH = 1604;

export function createRunActivity(
  events: Pick<ChatEventSignals, "activeRunId$" | "chatEvents$">,
  {
    diagnostics,
    resourceCatalog,
  }: {
    diagnostics: ReturnType<typeof createLiveDiagnostics>;
    resourceCatalog: ArtifactCatalogViewSignals;
  },
  activity: ReturnType<typeof createThreadActivitySummarySignals>,
) {
  const mounted$ = state<{ host: HTMLElement; reconcile: () => void } | null>(
    null,
  );
  const wide$ = state(false);
  const eligible$ = computed((get) => {
    return get(wide$) ? get(events.activeRunId$) : null;
  });
  const start$ = command(({ set }, runId: string, signal: AbortSignal) => {
    set(activity.observe$, runId, signal);
    set(diagnostics.pin$, runId);
    signal.addEventListener(
      "abort",
      () => {
        set(diagnostics.pin$, null);
      },
      { once: true },
    );
  });
  const subscription = createActiveRunSubscription(
    events.chatEvents$,
    eligible$,
    start$,
  );
  const syncLayout$ = command(({ get, set }) => {
    const mounted = get(mounted$);
    if (!mounted) {
      return;
    }
    const { host, reconcile } = mounted;
    set(wide$, host.clientWidth >= MIN_WIDTH && !host.ownerDocument.hidden);
    reconcile();
  });
  const mount$ = onRef(
    command(({ set }, host: HTMLElement, signal: AbortSignal) => {
      const reconcile = set(subscription.subscribe$, signal);
      set(mounted$, { host, reconcile });
      const update = () => {
        set(syncLayout$);
      };
      host.ownerDocument.addEventListener("visibilitychange", update, {
        signal,
      });
      signal.addEventListener(
        "abort",
        () => {
          set(mounted$, null);
          set(wide$, false);
        },
        { once: true },
      );
      update();
    }),
  );
  const current$ = computed((get) => {
    const runId = get(subscription.runId$);
    if (!runId) {
      return null;
    }
    const panel$ = computed(async (get) => {
      const result = await get(activity.thinkingSummaries$);
      return result?.runId === runId ? result.panel : undefined;
    });
    const devices$ = computed(async (get) => {
      const ids = (await get(panel$))?.connections;
      if (!ids?.length) {
        return [];
      }
      return (await get(remoteDeviceDirectory$)).filter((device) => {
        return device.connections.some((c) => {
          return c.kind === "desktop" && ids.includes(c.id);
        });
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
    return { runId, panel$, devices$, files$, frame$: diagnostics.frame$ };
  });
  return { mount$, syncLayout$, current$ };
}
