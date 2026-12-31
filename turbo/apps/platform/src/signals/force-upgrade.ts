import type {
  ApiFetcherResponse,
  ClientRoute,
} from "@okouai/api-contracts/client/types";
import {
  CLIENT_FORCE_UPGRADE_STATUS,
  CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";

function reportForceUpgradeRequired(): never {
  const okou = window._okou;
  if (!okou) {
    throw new Error("Platform lifecycle was not initialized");
  }
  okou.requireForceUpgrade();
  okou.rootSignal.throwIfAborted();
  throw new Error("Platform force upgrade did not abort root signal");
}

/**
 * Abort the running application lifecycle and reload (falling back to the
 * static upgrade prompt on a repeat 426 loop) when the API rejects this client
 * version with HTTP 426.
 */
export function reportForceUpgradeResponse(
  route: ClientRoute,
  response: Pick<ApiFetcherResponse, "status" | "headers">,
): void {
  if (response.status !== CLIENT_FORCE_UPGRADE_STATUS) {
    return;
  }
  // Providers can also return 426. Only Okou can require an app upgrade.
  if (
    route.responseMode === "proxy" &&
    response.headers.get(CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER) !== "okou"
  ) {
    return;
  }
  reportForceUpgradeRequired();
}
