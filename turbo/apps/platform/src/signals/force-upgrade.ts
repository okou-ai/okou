import { CLIENT_FORCE_UPGRADE_STATUS } from "@okouai/api-contracts/contracts/client-headers";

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
export function reportForceUpgradeResponse(response: {
  readonly status: number;
}): void {
  if (response.status === CLIENT_FORCE_UPGRADE_STATUS) {
    reportForceUpgradeRequired();
  }
}
