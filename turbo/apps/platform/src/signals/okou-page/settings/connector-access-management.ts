import { command, computed } from "ccstate";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import { pathname$, replaceSearchParams$, searchParams$ } from "../../route.ts";
import { ROUTES } from "../../route-paths.ts";

const PARAM = "connectorPermissions";

export const managedConnectorAccessSlug$ = computed((get) => {
  if (get(pathname$) !== ROUTES.connectors) {
    return null;
  }
  return (
    connectorSlugSchema.safeParse(get(searchParams$).get(PARAM)).data ?? null
  );
});

export const setConnectorAccessManagement$ = command(
  ({ get, set }, slug: ConnectorSlug | null) => {
    const params = new URLSearchParams(get(searchParams$));
    if (slug) {
      params.set(PARAM, slug);
    } else {
      params.delete(PARAM);
    }
    set(replaceSearchParams$, params);
  },
);
