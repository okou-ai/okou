import { CdpFault } from "./cdp/errors.ts";
import { detach, type Reason } from "../utils.ts";

/** Forward the original promise. Resource ownership is recorded on CDP faults. */
export function detachBrowser(
  promise: unknown,
  reason: Reason,
  description?: string,
): void {
  detach(promise, reason, description);
}

const recoveryOwner = Symbol("browser-recovery-owner");

/** Browser resource recovery owns this failure, including its rejected effects. */
export function claimBrowserFailure(error: Error): void {
  Object.defineProperty(error, recoveryOwner, { value: true });
  // Sentry already deduplicates CDP faults throughout their cause chains.
  // The recovery coordinator owns the only eventual report for this resource.
  if (error instanceof CdpFault) {
    error.reported = true;
  }
}

export function ownsBrowserFailure(error: unknown): boolean {
  const visited = new Set<Error>();
  let current = error;
  while (current instanceof Error && !visited.has(current)) {
    visited.add(current);
    if (recoveryOwner in current && current[recoveryOwner] === true) {
      return true;
    }
    current = current.cause;
  }
  return false;
}
