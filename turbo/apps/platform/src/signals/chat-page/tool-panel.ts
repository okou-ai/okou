import { panelSearchParams$, navigatePanel$ } from "../route.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { panelParams } from "./panel-location.ts";
import { createArtifactFeedback } from "./chat-thread-feedback.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { command, computed, state } from "ccstate";
import { createDevicePresenceScope } from "../computer-presence.ts";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { createThreadGallery } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { createThreadPanelSignals } from "./thread-panel.ts";
import { createHeaderAutomationSignals } from "./header-automation-menu.ts";

const toolLocation$ = computed((get) => {
  const params = get(panelSearchParams$);
  const kind = params.get("pnl_type");
  const id = params.get("pnl_threadId");
  switch (kind) {
    case "attachment": {
      const attachmentId = params.get("pnl_attachmentId");
      return id !== null && attachmentId
        ? { kind, threadId: id, attachmentId }
        : null;
    }
    case "artifact":
    case "browser":
    case "automations": {
      return id !== null ? { kind, threadId: id, attachmentId: null } : null;
    }
    case "artifacts":
    case "computers": {
      return { kind, threadId: id ?? "", attachmentId: null };
    }
    default: {
      return null;
    }
  }
});

export const computersPanelPresence = createDevicePresenceScope();

// This graph never owns a transcript, a composer or a message card.
// setupToolPanel$ creates and clears the instance for each panel session.
const runtime$ = state<ToolPanel | null>(null);
export const hasToolLocation$ = computed((get) => {
  return get(toolLocation$) !== null;
});
export const toolPanel$ = computed((get) => {
  return get(runtime$);
});
function createToolPanel(threadId: string, attachmentId: string | null) {
  const catalog = createThreadGallery(threadId);
  const panel = createThreadPanelSignals(threadId, catalog, attachmentId);
  const headerAutomations = createHeaderAutomationSignals(threadId, panel);
  const feedback = createArtifactFeedback(threadId);
  return {
    threadId,
    panel,
    headerAutomations,
    feedback,
  };
}
export interface ToolPanel {
  readonly threadId: string;
  readonly feedback: ReturnType<typeof createArtifactFeedback>;
  readonly panel: ReturnType<typeof createThreadPanelSignals>;
  readonly headerAutomations: ReturnType<typeof createHeaderAutomationSignals>;
}
export const openToolArtifact$ = command(
  ({ get, set }, artifact: ArtifactSummary) => {
    const owner = get(toolPanel$);
    set(
      navigatePanel$,
      panelParams({
        type: "artifact",
        artifactId: artifact.id,
        threadId: owner?.threadId || undefined,
        artifactSource:
          !owner?.threadId && get(workspaceModeEnabled$) ? "panel" : undefined,
      }),
    );
  },
);
export const clearToolPanel$ = command(({ set }) => {
  set(runtime$, null);
});
export const setupToolPanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const location = get(toolLocation$);
    if (!location) {
      return;
    }
    const owner = createToolPanel(location.threadId, location.attachmentId);
    set(runtime$, owner);
    const { panel, threadId, headerAutomations } = owner;
    const params = get(panelSearchParams$);
    const { kind } = location;
    if (kind === "computers") {
      set(computersPanelPresence.start$, signal);
    }
    if (kind === "automations") {
      set(headerAutomations.reloadAutomations$);
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: "chatThreadAutomationsChanged:" + threadId,
          invalidations: [headerAutomations.reloadAutomations$],
        },
        signal,
      );
    }
    if (kind === "artifacts") {
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: threadId
            ? chatArtifactCatalogChangedEvent(threadId)
            : artifactChangedTopic,
          invalidations: [panel.artifactCatalog.reload$],
        },
        signal,
      );
    }
    if (
      kind === "attachment" ||
      (kind === "artifact" && params.has("pnl_artifactId"))
    ) {
      await set(panel.openArtifact$, signal);
    }
  },
);
export const toolAttachment$ = computed((get) => {
  const owner = get(toolPanel$);
  return owner?.panel.attachment ? get(owner.panel.attachment.ref$) : undefined;
});
export const emptyTarget$ = computed(() => {
  return null;
});
