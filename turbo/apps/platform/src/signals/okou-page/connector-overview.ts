import {
  refreshConnectorDirectory$,
  localConnectorAccounts$,
  usingConnectorDirectory$,
} from "../connector-directory.ts";
import { command, computed, state } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { customConnectorAccountProjectionVersion$ } from "./connector-account-projection.ts";
import { connectedConnectorsContract } from "@okouai/api-contracts/client/connected-connectors";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";

const connectedVersion$ = state(0);

const userConnectedConnectors$ = computed(async (get) => {
  get(connectedVersion$);
  const result = await accept(
    get(apiClient$)(connectedConnectorsContract).list(),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

// One custom-only overview supplies both badge membership and sidebar labels.
const directoryOverview$ = computed(async (get) => {
  get(connectedVersion$);
  get(customConnectorAccountProjectionVersion$);
  const client = get(apiClient$)(chatConnectorAccessContract);
  const result = await accept(
    client.memberOverview({ query: { directorySlugs: "" } }),
    [200, 400],
    undefined,
    { showErrorToast: false },
  );
  // A strict older API rejects the query. A successful empty list is final.
  return result.status === 400 ? undefined : result.body;
});

export const customOverview$ = computed(async (get) => {
  // Only a label consumer needs the old overview on rollback.
  const entries =
    (await get(directoryOverview$)) ??
    (
      await accept(
        get(apiClient$)(chatConnectorAccessContract).memberOverview({
          query: {},
        }),
        [200],
      )
    ).body;
  return entries.filter(({ target }) => {
    return target.kind === "custom";
  });
});
export const savedCustomIds$ = computed(async (get) => {
  if (get(usingConnectorDirectory$)) {
    const entries = await get(directoryOverview$);
    // Installed overviews lack the managed marker. Only the installed
    // membership endpoint can distinguish a managed target from a card.
    if (
      entries?.every(({ target, integrationManaged }) => {
        return target.kind !== "custom" || integrationManaged !== undefined;
      })
    ) {
      return entries.flatMap(({ target, integrationManaged }) => {
        return target.kind === "custom" && !integrationManaged
          ? [target.customConnectorId]
          : [];
      });
    }
  }
  return (await get(userConnectedConnectors$)).customConnectors.flatMap(
    (item) => {
      return item.integrationManaged ? [] : [item.id];
    },
  );
});
export const savedBuiltinSlugs$ = computed(async (get) => {
  const localAccounts = await get(localConnectorAccounts$);
  return new Set(
    localAccounts
      ? localAccounts.map((row) => {
          return row.connectorSlug;
        })
      : (await get(userConnectedConnectors$)).builtinConnectors.map((item) => {
          return item.slug;
        }),
  );
});

export const reloadUserConnectedConnectors$ = command(({ set }) => {
  set(refreshConnectorDirectory$);
  set(connectedVersion$, (version) => {
    return version + 1;
  });
});
