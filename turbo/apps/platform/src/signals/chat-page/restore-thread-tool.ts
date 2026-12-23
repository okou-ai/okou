import { command } from "ccstate";
import { computers$ } from "../computer-signals.ts";
import { pathParams$, searchParams$ } from "../route.ts";
import type { ChatPanelSignals } from "./chat-panel-signals.ts";
import { openThreadRemote$ } from "./panel-coordinator.ts";

const restoreRemote$ = command(
  async (
    { get, set },
    thread: ChatPanelSignals | null,
    panel: "desktop" | "terminal" | "dashboard",
    signal: AbortSignal,
  ) => {
    const params = get(searchParams$);
    const connectionId = params.get("connectionId");
    if (!connectionId) {
      return;
    }
    const computer = (await get(computers$)).get(connectionId);
    const name = computer && (await get(computer.name$));
    signal.throwIfAborted();
    if (name && get(searchParams$) === params) {
      set(openThreadRemote$, thread?.threadId, {
        type: panel,
        connectionId,
        name,
      });
    }
  },
);

export const restoreThreadTool$ = command(
  async (
    { get, set },
    thread: ChatPanelSignals | null,
    signal: AbortSignal,
  ) => {
    const params = get(searchParams$);
    const panel = params.get("panel");
    const owner = params.get("threadId") ?? get(pathParams$)?.threadId;
    if (thread && owner !== thread.threadId) {
      return;
    }
    if (panel === "desktop" || panel === "terminal" || panel === "dashboard") {
      await set(restoreRemote$, thread, panel, signal);
      return;
    }
    if (!thread) {
      return;
    }
    switch (panel) {
      case "artifacts":
      case "browser":
      case "automations": {
        set(thread.panel.open$, { type: panel }, signal);
        if (panel === "automations") {
          set(thread.headerAutomations.reloadAutomations$);
        }
        if (panel === "artifacts") {
          set(thread.panel.artifactCatalog.selectArtifact$, null);
        }
        return;
      }
      case "computers": {
        set(thread.panel.open$, { type: "remote-access" }, signal);
        return;
      }
      case "artifact": {
        const id = params.get("artifactId");
        if (id) {
          await set(thread.panel.openCatalogArtifact$, id, signal);
        }
      }
    }
  },
);
