import { panelSearchParams$, updatePanelParams$ } from "../route.ts";
import { panelParams } from "./panel-location.ts";
import { setupAttachmentPanel$ } from "./attachment-panel.ts";
import { createArtifactFeedback } from "./chat-thread-feedback.ts";
import { command, computed, state } from "ccstate";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$, setAblyLoop$ } from "../realtime.ts";
import { createThreadGallery } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { createMessageArtifactDetails } from "./chat-artifact-preview.ts";
import { createThreadPanelSignals } from "./thread-panel.ts";
import { createHeaderAutomationSignals } from "./header-automation-menu.ts";
import { authenticatedSessionKey$ } from "../auth.ts";

const toolId$ = computed((get) => {
  const params = get(panelSearchParams$);
  const id = params.get("pnl_threadId");
  switch (params.get("pnl_type")) {
    case "attachment": {
      return params.has("pnl_attachmentId") ? id : null;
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
  return get(panelSearchParams$).get("pnl_attachmentId");
});
// This graph never owns a transcript, a composer or a message card.
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.failed$
export const toolPanel$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(toolKind$);
  const threadId = get(toolId$);
  if (threadId === null) {
    return null;
  }
  return createToolPanel(threadId);
});
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.failed$
function createToolPanel(threadId: string) {
  const catalog = createThreadGallery(threadId);
  const panel = createThreadPanelSignals(
    threadId,
    catalog,
    createMessageArtifactDetails(threadId),
  );
  const headerAutomations = createHeaderAutomationSignals(threadId, panel);
  const failed$ = state(false);
  const reload$ = command(async ({ set }, signal: AbortSignal) => {
    set(catalog.reload$);
    await set(panel.refreshPreviewSessions$, signal);
    return false;
  });
  const feedback = createArtifactFeedback(threadId);
  return { threadId, panel, headerAutomations, reload$, feedback, failed$ };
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
    const { panel, threadId, headerAutomations, reload$ } = owner;
    const params = get(panelSearchParams$);
    const kind = params.get("pnl_type");
    if (kind === "attachment") {
      const id = get(attachmentId$);
      if (!id) {
        return;
      }
      for (const topic of [
        artifactChangedTopic,
        chatArtifactCatalogChangedEvent(threadId),
      ]) {
        set(
          setAblyInvalidationLoop$,
          {
            scope: "member",
            topic,
            invalidations: [panel.refreshAttachmentPreviews$],
          },
          signal,
        );
      }
      const [loaded] = await Promise.allSettled([
        set(setupAttachmentPanel$, threadId, id, panel, signal),
      ]);
      signal.throwIfAborted();
      set(owner.failed$, loaded.status !== "fulfilled" || !loaded.value);
      return;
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
    if (kind === "artifacts" || kind === "artifact") {
      const topics = threadId
        ? [artifactChangedTopic, chatArtifactCatalogChangedEvent(threadId)]
        : [artifactChangedTopic];
      for (const topic of topics) {
        set(
          setAblyLoop$,
          { scope: "member", topic, loopCommand$: reload$ },
          signal,
        );
      }
      const artifactId = params.get("pnl_artifactId");
      if (kind === "artifact" && artifactId) {
        await set(panel.openCatalogArtifact$, artifactId, signal);
        signal.throwIfAborted();
      }
    }
  },
);
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.failed$
export const unavailableAttachment$ = computed((get) => {
  const owner = get(toolPanel$);
  return owner && get(owner.failed$) ? owner : null;
});
export const emptyTarget$ = computed(() => {
  return null;
});
