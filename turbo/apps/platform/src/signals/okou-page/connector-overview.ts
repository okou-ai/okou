import { command, computed, state } from "ccstate";
import { connectedConnectorsContract } from "@okouai/api-contracts/client/connected-connectors";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { resetSignal } from "../utils.ts";

function resourceRequests(signal?: AbortSignal) {
  return {
    connected: async (createClient: ApiClientFactory) => {
      const result = await accept(
        createClient(connectedConnectorsContract).list({
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      return result.body;
    },
  };
}
/** Resource snapshots belong to their visible consumer, never to an Ably loop. */
export function createConnectorResourceSignals() {
  const connectedVersion$ = state(0);
  const requests$ = state(resourceRequests());
  const openedVersion$ = state(0);
  const resetRequests$ = resetSignal();
  const connected$ = computed(async (get) => {
    get(connectedVersion$);
    return await get(requests$).connected(get(apiClient$));
  });
  const open$ = command(
    ({ set }, watchConnectors: boolean, signal: AbortSignal) => {
      const ownerSignal = set(resetRequests$, signal);
      set(requests$, resourceRequests(ownerSignal));
      if (watchConnectors) {
        set(
          setAblyInvalidationLoop$,
          {
            topic: "connector:changed",
            invalidations: [reloadConnected$],
          },
          ownerSignal,
        );
      }
      set(openedVersion$, (version) => {
        return version + 1;
      });
    },
  );
  const close$ = command(({ set }) => {
    set(resetRequests$);
  });
  const reloadConnected$ = command(({ set }) => {
    set(connectedVersion$, (version) => {
      return version + 1;
    });
  });
  return {
    connected$,
    open$,
    close$,
    openedVersion$: computed((get) => {
      return get(openedVersion$);
    }),
    reloadConnected$,
  };
}

const directory = createConnectorResourceSignals();
export const userConnectedConnectors$ = directory.connected$;
export const reloadUserConnectedConnectors$ = directory.reloadConnected$;
