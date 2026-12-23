import { artifactIdFromCatalogSearchParams } from "../artifacts-page/artifact-location.ts";
import { command } from "ccstate";
import { pathParams$, searchParams$ } from "../route.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";
export const restoreThreadTool$ = command(
  async ({ get, set }, thread: ChatPanelSignals, signal: AbortSignal) => {
    const params = get(searchParams$);
    const panel = params.get("panel");
    const owner = params.get("threadId") ?? get(pathParams$)?.threadId;
    if (owner !== thread.threadId) {
      return;
    }
    switch (panel) {
      case "automations": {
        set(thread.headerAutomations.reloadAutomations$);
        return;
      }
      case "artifact": {
        const id = artifactIdFromCatalogSearchParams(params);
        if (id) {
          await set(thread.panel.openCatalogArtifact$, id, signal);
        }
      }
    }
  },
);
