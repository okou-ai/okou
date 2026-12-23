import { command, computed } from "ccstate";
import { chatArtifactCatalogChangedEvent } from "@okouai/api-contracts/validators/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { searchParams$ } from "../route.ts";
import { setAblyInvalidationLoop$, setAblyLoop$ } from "../realtime.ts";
import { createThreadArtifactCatalogs } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { createMessageArtifactDetails } from "./chat-artifact-preview.ts";
import { createThreadPanelSignals } from "./thread-panel.ts";
import { createHeaderAutomationSignals } from "./header-automation-menu.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { changePanel$ } from "./panel-location.ts";

const toolId$ = computed((get) => {
  const params = get(searchParams$);
  const id = params.get("threadId");
  switch (params.get("panel")) {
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

// This graph never owns a transcript, a composer or a message card.
export const toolPanel$ = computed((get) => {
  get(authenticatedSessionKey$);
  const threadId = get(toolId$);
  if (threadId === null) {
    return null;
  }
  return createToolPanel(threadId);
});
function createToolPanel(threadId: string) {
  const catalog = createThreadArtifactCatalogs(threadId).gallery;
  const panel = createThreadPanelSignals(
    threadId,
    catalog,
    createMessageArtifactDetails(threadId),
  );
  const headerAutomations = createHeaderAutomationSignals(threadId, panel);
  const reload$ = command(async ({ set }, signal: AbortSignal) => {
    set(catalog.reload$);
    await set(panel.refreshPreviewSessions$, signal);
    return false;
  });
  return { threadId, panel, headerAutomations, reload$ };
}
export interface ToolPanel {
  readonly threadId: string;
  readonly panel: ReturnType<typeof createThreadPanelSignals>;
  readonly headerAutomations: ReturnType<typeof createHeaderAutomationSignals>;
}
export const openToolArtifact$ = command(({ get, set }, artifactId: string) => {
  const owner = get(toolPanel$);
  set(changePanel$, {
    panel: "artifact",
    artifactId,
    threadId: owner?.threadId || undefined,
  });
});
export const setupToolPanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const owner = get(toolPanel$);
    if (!owner) {
      return;
    }
    const { panel, threadId, headerAutomations, reload$ } = owner;
    const params = get(searchParams$);
    const kind = params.get("panel");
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
      const artifactId = params.get("artifactId");
      if (kind === "artifact" && artifactId) {
        await set(panel.openCatalogArtifact$, artifactId, signal);
        signal.throwIfAborted();
      }
    }
  },
);
export const ignoreSourceRef$ = command(
  (_context, _element: HTMLElement | null) => {
    return undefined;
  },
);

export const emptyTarget$ = computed(() => {
  return null;
});
