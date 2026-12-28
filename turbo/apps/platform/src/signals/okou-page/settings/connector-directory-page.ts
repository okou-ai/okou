import { computed } from "ccstate";
import { connectedConnectorsBadge$ } from "../connector-accounts.ts";
import { filteredDirectoryCustomConnectors$ } from "./connector-directory-custom.ts";
import { connectorCatalogDiscovery$ } from "./connectors.ts";

/** Scalar projections keep catalog/account waves inside their visible leaves. */
export const connectorDirectoryPageSignals = Object.freeze({
  catalogCount$: computed(async (get) => {
    return (await get(connectorCatalogDiscovery$)).totalConnectorCount;
  }),
  connectedCount$: computed(async (get) => {
    return (await get(connectedConnectorsBadge$)).count;
  }),
  customCount$: computed(async (get) => {
    return (await get(filteredDirectoryCustomConnectors$)).length;
  }),
});
