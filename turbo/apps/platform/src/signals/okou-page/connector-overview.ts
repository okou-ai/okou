import { command, computed, state } from "ccstate";
import { connectedConnectorsContract } from "@okouai/api-contracts/client/connected-connectors";
import { phoneUseContract } from "@okouai/api-contracts/client/phone-use";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { resetSignal } from "../utils.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";

function resourceRequests(signal?: AbortSignal) {
  return {
    phones: async (createClient: ApiClientFactory) => {
      const result = await accept(
        createClient(phoneUseContract).devices({ fetchOptions: { signal } }),
        [200],
        signal,
        { showErrorToast: false },
      );
      return result.body.devices;
    },
    phoneGrant: async (createClient: ApiClientFactory, threadId: string) => {
      const result = await accept(
        createClient(phoneUseContract).chatGrant({
          params: { threadId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      return result.body.selection;
    },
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
export function createConnectorResourceSignals(threadId?: string) {
  const connectedVersion$ = state(0);
  const phonesVersion$ = state(0);
  const requests$ = state(resourceRequests());
  const openedVersion$ = state(0);
  const resetRequests$ = resetSignal();
  const connected$ = computed(async (get) => {
    get(connectedVersion$);
    return await get(requests$).connected(get(apiClient$));
  });
  const phoneUseDevices$ = computed(async (get) => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.PhoneUse]) {
      return [];
    }
    get(phonesVersion$);
    return await get(requests$).phones(get(apiClient$));
  });
  const reloadPhoneUseDevices$ = command(({ set }) => {
    set(phonesVersion$, (version) => {
      return version + 1;
    });
  });
  const phoneUseGrant$ = computed(async (get) => {
    if (
      !threadId ||
      !(await get(featureSwitches$))[FeatureSwitchKey.PhoneUse]
    ) {
      return null;
    }
    get(phonesVersion$);
    return await get(requests$).phoneGrant(get(apiClient$), threadId);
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
    phoneUseDevices$,
    phoneUseGrant$,
    reloadPhoneUseDevices$,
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
