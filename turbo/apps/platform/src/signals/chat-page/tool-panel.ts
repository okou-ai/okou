import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import { panelParams } from "./panel-location.ts";
import { createArtifactFeedback } from "./chat-thread-feedback.ts";
import { command, computed } from "ccstate";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { createThreadGallery } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { createThreadPanelSignals } from "./thread-panel.ts";
import { createHeaderAutomationSignals } from "./header-automation-menu.ts";
import { authenticatedSessionKey$ } from "../auth.ts";

const toolId$ = computed((get) => {
  const params = get(panelSearchParams$);
  const id = params.get("pnl_threadId");
  switch (params.get("pnl_type")) {
    case "attachment": {
      return params.get("pnl_attachmentId") ? id : null;
    }
    case "artifact": {
      return id;
    }
    case "artifacts":
    case "computers": {
      return id ?? "";
    }
    case "browser":
    case "automations": {
      return id;
    }
    default: {
      return null;
    }
  }
});

const toolKind$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_type");
});
const attachmentId$ = computed((get) => {
  return get(toolKind$) === "attachment"
    ? get(panelSearchParams$).get("pnl_attachmentId")
    : null;
});
// This graph never owns a transcript, a composer or a message card.
export const toolPanel$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(toolKind$);
  const threadId = get(toolId$);
  if (threadId === null) {
    return null;
  }
  return createToolPanel(threadId, get(attachmentId$));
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
export const openToolArtifact$ = command(({ get, set }, artifactId: string) => {
  const owner = get(toolPanel$);
  set(
    updatePanelParams$,
    panelParams({
      type: "artifact",
      artifactId,
      threadId: owner?.threadId || undefined,
    }),
  );
});
export const setupToolPanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const owner = get(toolPanel$);
    if (!owner) {
      return;
    }
    const { panel, threadId, headerAutomations } = owner;
    const params = get(panelSearchParams$);
    const kind = params.get("pnl_type");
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
