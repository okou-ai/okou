import { command, computed } from "ccstate";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import { workspaceModeEnabled$ } from "../../external/feature-switch.ts";
import {
  panelRouteParams$,
  replacePanelParams$,
  pathname$,
  replaceSearchParams$,
  searchParams$,
} from "../../route.ts";
import { ROUTES } from "../../route-paths.ts";

const PARAM = "connectorPermissions";

export const panelConnectorSlug$ = computed((get) => {
  const panel = get(panelRouteParams$);
  if (
    !get(workspaceModeEnabled$) ||
    panel.get("pnl_type") !== "connector" ||
    panel.has("pnl_customConnectorId")
  ) {
    return null;
  }
  return (
    connectorSlugSchema.safeParse(panel.get("pnl_connectorSlug")).data ?? null
  );
});

export const panelPermissions$ = computed((get) => {
  return get(panelRouteParams$).get("pnl_connectorPermissions") === "1"
    ? get(panelConnectorSlug$)
    : null;
});

export const managedConnectorAccessSlug$ = computed((get) => {
  const panel = get(panelPermissions$);
  if (panel) {
    return panel;
  }
  if (get(pathname$) !== ROUTES.connectors) {
    return null;
  }
  return (
    connectorSlugSchema.safeParse(get(searchParams$).get(PARAM)).data ?? null
  );
});

export const setConnectorAccessManagement$ = command(
  ({ get, set }, slug: ConnectorSlug | null, inPanel = false) => {
    if (inPanel || (!slug && get(panelPermissions$))) {
      const panel = new URLSearchParams(get(panelRouteParams$));
      if (slug && slug === get(panelConnectorSlug$)) {
        panel.set("pnl_connectorPermissions", "1");
      } else {
        panel.delete("pnl_connectorPermissions");
      }
      set(replacePanelParams$, panel);
      return;
    }
    const params = new URLSearchParams(get(searchParams$));
    if (slug) {
      params.set(PARAM, slug);
    } else {
      params.delete(PARAM);
    }
    set(replaceSearchParams$, params);
  },
);
