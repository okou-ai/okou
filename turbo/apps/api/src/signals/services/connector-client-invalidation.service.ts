import { command } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorChangedPayload } from "@okouai/api-contracts/contracts/realtime";

import { logger } from "../../lib/log";
import { publishMemberSignal$ } from "../external/realtime";
import { settleIncludingAbort } from "../utils";

const L = logger("ConnectorClientInvalidation");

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
 * Attempts the built-in connector notification after an authoritative mutation
 * commits, then surfaces any request abort observed across that boundary.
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
    const capturedAbort =
      args.previouslyCapturedAbort ??
      (signal.aborted ? { reason: signal.reason } : undefined);
    // eslint-disable-next-line api/signal-check-await -- An abort captured before this notice outranks the current signal.
    const outcome = await settleIncludingAbort(
      set(publishMemberSignal$, args, "connector:changed", {
        connectorSlug: args.connectorSlug,
      } satisfies ConnectorChangedPayload),
    );
    if (!outcome.ok) {
      L.warn("Failed to publish connector client invalidation", {
        kind: "builtin",
        audience: "member",
        userId: args.userId,
        connectorSlug: args.connectorSlug,
        recipientUserId: args.userId,
        error: outcome.error,
      });
    }
    if (capturedAbort) {
      throw capturedAbort.reason;
    }
    signal.throwIfAborted();
  },
);
