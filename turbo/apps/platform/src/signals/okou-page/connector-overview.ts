import { command, computed, state } from "ccstate";
import { connectedConnectorsContract } from "@okouai/api-contracts/client/connected-connectors";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";

const connectedVersion$ = state(0);

export const userConnectedConnectors$ = computed(async (get) => {
  get(connectedVersion$);
  const result = await accept(
    get(apiClient$)(connectedConnectorsContract).list(),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

export const reloadUserConnectedConnectors$ = command(({ set }) => {
  set(connectedVersion$, (version) => {
    return version + 1;
  });
});
