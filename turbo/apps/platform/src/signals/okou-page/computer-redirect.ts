import { command } from "ccstate";
import { createElement } from "react";
import { uuid } from "zod";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { updatePage$ } from "../react-router.ts";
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
      return panelParams({ type: "node", deviceId, tool: "desktop" });
    }
    case "terminal": {
      return panelParams({
        type: "node",
        deviceId,
        tool: "terminal",
        sessionId: uuid().safeParse(session).data,
      });
    }
    case "agent": {
      return panelParams({
        type: "node",
        deviceId,
        tool: "agent",
        agentSession: session,
      });
    }
    default: {
      return panelParams({ type: "node", deviceId });
    }
  }
}

function createComputerRedirect(tool?: ComputerRedirectTool) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const deviceId = uuid().safeParse(get(pathParams$)?.deviceId).data;
    if (!deviceId) {
      set(updatePage$, createElement(NotFoundPage));
      await set(hideAppSkeleton$, signal);
      return;
    }
    set(detachedNavigateTo$, ROUTES.home, {
      panel: computerRedirectPanel(deviceId, tool, get(searchParams$)),
      replace: true,
    });
  });
}

export const setupComputerDetailRedirect$ = createComputerRedirect();
export const setupComputerDesktopRedirect$ = createComputerRedirect("desktop");
export const setupComputerTerminalRedirect$ =
  createComputerRedirect("terminal");
export const setupComputerAgentSessionsRedirect$ =
  createComputerRedirect("agent");
