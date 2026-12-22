import { command } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorChangedPayload } from "@okouai/api-contracts/contracts/realtime";

import { publishMemberSignal$ } from "../external/realtime";

/** A member's saved accounts changed. No account details belong in the notice. */
export const publishCustomConnectorChanged$ = command(
  (
    { set },
    owner: { readonly userId: string; readonly orgId: string },
    customConnectorId: string,
  ) => {
    return set(publishMemberSignal$, owner, "connector:changed", {
      customConnectorId,
    } satisfies ConnectorChangedPayload);
  },
);

export interface CapturedConnectorClientInvalidationAbort {
  readonly reason: unknown;
}

/**
 * Notifies clients after an authoritative mutation commits, then surfaces the
 * request abort. One the caller captured earlier outranks the current signal.
 */
export const publishBuiltinConnectorInvalidationAfterCommit$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly connectorSlug: ConnectorSlug;
      readonly previouslyCapturedAbort?: CapturedConnectorClientInvalidationAbort;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    // Registers background work, so clients hear about the committed change
    // even when the request has already aborted.
    const notified = set(publishMemberSignal$, args, "connector:changed", {
      connectorSlug: args.connectorSlug,
    } satisfies ConnectorChangedPayload);
    if (args.previouslyCapturedAbort) {
      throw args.previouslyCapturedAbort.reason;
    }
    signal.throwIfAborted();
    await notified;
  },
);
