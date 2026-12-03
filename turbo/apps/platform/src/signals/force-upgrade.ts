import { CLIENT_FORCE_UPGRADE_STATUS } from "@okouai/api-contracts/contracts/client-headers";

function createForceUpgradeAbortError(): DOMException {
  return new DOMException("Client upgrade required", "AbortError");
}

function reportForceUpgradeRequired(): never {
  const okou = window._okou;
  okou?.requireForceUpgrade();
  if (okou?.rootSignal.aborted) {
    okou.rootSignal.throwIfAborted();
  }
  throw createForceUpgradeAbortError();
}

/**
 * Abort the running application lifecycle and reveal the static upgrade prompt
 * when the API rejects this client version with HTTP 426.
 */
export function reportForceUpgradeResponse(response: {
  readonly status: number;
}): void {
  if (response.status === CLIENT_FORCE_UPGRADE_STATUS) {
    reportForceUpgradeRequired();
  }
}
