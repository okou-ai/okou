import {
  refreshConnectorDirectory$,
  localConnectorAccounts$,
} from "../connector-directory.ts";
import { command, computed, state } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { customConnectorAccountProjectionVersion$ } from "./connector-account-projection.ts";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";

const connectedVersion$ = state(0);

// One custom-only overview supplies both badge membership and sidebar labels.
const directoryOverview$ = computed(async (get) => {
  get(connectedVersion$);
  get(customConnectorAccountProjectionVersion$);
  const client = get(apiClient$)(chatConnectorAccessContract);
  const result = await accept(
    client.memberOverview({ query: { directorySlugs: "" } }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

export const customOverview$ = computed(async (get) => {
  const entries = await get(directoryOverview$);
  return entries.filter(({ target }) => {
    return target.kind === "custom";
  });
});

export const savedCustomIds$ = computed(async (get) => {
  const entries = await get(directoryOverview$);
  return entries.flatMap(({ target, integrationManaged }) => {
    return target.kind === "custom" && !integrationManaged
      ? [target.customConnectorId]
      : [];
  });
});

export const savedBuiltinSlugs$ = computed(async (get) => {
  const localAccounts = (await get(localConnectorAccounts$)) ?? [];
  return new Set(
    localAccounts.map((row) => {
      return row.connectorSlug;
    }),
  );
});

export const reloadUserConnectedConnectors$ = command(({ set }) => {
  set(refreshConnectorDirectory$);
  set(connectedVersion$, (version) => {
    return version + 1;
  });
});
