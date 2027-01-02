import { command, type Command } from "ccstate";
import { uuid } from "zod";
import { panelParams } from "../chat-page/panel-location.ts";
import { detachedNavigateTo$, pathParams$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

type ComputerRedirectTool = "desktop" | "terminal" | "agent";

function computerRedirectPanel(
  deviceId: string,
  tool: ComputerRedirectTool | undefined,
  search: URLSearchParams,
) {
  const session = search.get("session") || undefined;
  switch (tool) {
    case "desktop": {
      return panelParams({
        type: "node",
        deviceId,
        tool: "desktop",
        fullscreen: "1",
      });
    }
    case "terminal": {
      return panelParams({
        type: "node",
        deviceId,
        tool: "terminal",
        sessionId: uuid().safeParse(session).data,
        fullscreen: "1",
      });
    }
    case "agent": {
      return panelParams({
        type: "node",
        deviceId,
        tool: "agent",
        agentSession: session,
        fullscreen: "1",
      });
    }
    default: {
      return panelParams({ type: "node", deviceId, fullscreen: "1" });
    }
  }
}

export function createComputerRedirect(
  onNotFound$: Command<Promise<void>, [AbortSignal]>,
  tool?: ComputerRedirectTool,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const deviceId = uuid().safeParse(get(pathParams$)?.deviceId).data;
    if (!deviceId) {
      await set(onNotFound$, signal);
      return;
    }
    set(detachedNavigateTo$, ROUTES.home, {
      panel: computerRedirectPanel(deviceId, tool, get(searchParams$)),
      replace: true,
    });
  });
}
