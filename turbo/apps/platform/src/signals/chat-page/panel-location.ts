import { computed } from "ccstate";
import { activeRoute$ } from "../active-route.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import {
  panelRouter,
  panelRouteParams$,
  panelSearchParams$,
  sideChatId,
} from "../route.ts";

import { isPanel, type PanelType } from "../panel-routes.ts";

export const panelSession$ = computed((get) => {
  return get(panelRouter.session$);
});

export const panelCollapsed$ = computed((get) => {
  const params = get(panelRouteParams$);
  return (
    !get(mobileChatViewport$) &&
    isPanel(params.get("pnl_type")) &&
    params.get("pnl_collapsed") === "1"
  );
});

export function panelParams(
  fields: { type: PanelType } & Record<string, string | undefined>,
) {
  const next = new URLSearchParams();
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined) {
      next.set("pnl_" + key, value);
    }
  }
  return next;
}

// Both the conversation and new-chat headers can restore a folded panel.
export const panelGuideAvailable$ = computed((get) => {
  const route = get(activeRoute$);
  return (
    get(workspaceModeEnabled$) &&
    (route === "home" || route === "project" || route === "chat")
  );
});

export const panelStartOpen$ = computed((get) => {
  return (
    get(panelSearchParams$).get("pnl_type") === "start" &&
    get(panelGuideAvailable$)
  );
});

export const sideChatId$ = computed((get) => {
  return sideChatId(get(panelSearchParams$));
});
