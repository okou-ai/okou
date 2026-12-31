import { command } from "ccstate";
import type { PendingConnectorAuthorization } from "@okouai/api-contracts/contracts/connector-accounts";
import { conflict } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { checkReverification$ } from "../auth/reverification";
import { readConnectorResolver$ } from "../services/connector-action-resolver.service";
import { confirmConnectorAuthorization$ } from "../services/connector-oauth-confirmation.service";
import { readAuthorizationPolicy$ } from "./connectors";
import { resolveCustomOAuthStart$ } from "./custom-connectors-oauth2";

const unavailable = conflict("Connector authorization is no longer available");
const grantKinds = {
  builtin: "auth-code",
  openid: "openid-auth",
  automatic: "automatic",
} as const;

// An action can release only its original provider URL. Re-apply the start
// policy before exchanging the pending attempt for a one-time browser proof.
export const openConnectorAction$ = command(
  async (
    { get, set },
    id: string,
    pending: PendingConnectorAuthorization,
    signal: AbortSignal,
  ) => {
    const denied = await set(checkReverification$, "connectorAuthorization");
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
    const { family, target, authMethod, account } = pending;
    if (target.kind === "custom") {
      if (family !== "custom" || authMethod !== "oauth") {
        return unavailable;
      }
      const { orgId, userId } = get(organizationAuthContext$);
      const resolved = await set(
        resolveCustomOAuthStart$,
        { orgId, userId, connectorId: target.customConnectorId },
        account,
        signal,
      );
      signal.throwIfAborted();
      if ("status" in resolved) {
        return resolved;
      }
      return set(
        confirmConnectorAuthorization$,
        {
          id,
          family,
          authMethod,
          account: resolved.managedFeishu?.account ?? account,
          target: {
            customId: resolved.existing.id,
            storageVersion: resolved.existing.storageVersion,
          },
        },
        signal,
      );
    }
    if (family === "custom") {
      return unavailable;
    }
    const { connectorSlug } = target;
    if (family !== "automatic") {
      const policy = await set(readAuthorizationPolicy$, connectorSlug);
      signal.throwIfAborted();
      if ("status" in policy) {
        return policy;
      }
    }
    const resolver = await set(readConnectorResolver$, [connectorSlug]);
    signal.throwIfAborted();
    const method = resolver.resolveNewActionMethod({
      connectorSlug,
      authMethodId: authMethod,
      expectedGrantKind: grantKinds[family],
    });
    if (!method.ok) {
      return unavailable;
    }
    return set(
      confirmConnectorAuthorization$,
      {
        id,
        family,
        account,
        authMethod: method.authMethodId,
        target: { slug: connectorSlug },
      },
      signal,
    );
  },
);
