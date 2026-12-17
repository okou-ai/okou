import { command } from "ccstate";
import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";

import { badRequestMessage } from "../../lib/error";
import { authorization$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { verifyFirewallToken } from "../auth/tokens";
import { admitCustomConnectorNetworkRequest$ } from "../services/custom-connector-network-auth.service";
import {
  resolveBillableFirewallCacheExpiry$,
  prepareFirewallAuthResponse$,
  admitPreparedFirewallAuthResponse$,
} from "../services/agent-webhook-firewall-auth.service";

const firewallAuthBody$ = bodyResultOf(runWebhookContract.firewallAuth);

const missingAuthorizationResponse = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Missing authorization",
      code: "UNAUTHORIZED",
    }),
  }),
});

const invalidTokenResponse = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Invalid token",
      code: "UNAUTHORIZED",
    }),
  }),
});

const invalidBodyResponse = badRequestMessage("Invalid firewall auth body");

function unsupportedIntent(intent: { readonly kind: string } | undefined) {
  return intent !== undefined && intent.kind !== "direct";
}

const firewallAuthRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const authHeader = get(authorization$);
    const token = authHeader?.startsWith("Bearer ")
      ? authHeader.slice("Bearer ".length)
      : null;
    if (!token) {
      return missingAuthorizationResponse;
    }
    const auth = verifyFirewallToken(token);
    if (!auth) {
      return invalidTokenResponse;
    }

    const bodyResult = await get(firewallAuthBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      if (
        bodyResult.response.body.error.message ===
        "Invalid JSON in request body"
      ) {
        return badRequestMessage("Invalid JSON body");
      }
      return invalidBodyResponse;
    }

    const { networkIntent, networkRequest } = bodyResult.data;
    if ([networkIntent, networkRequest?.intent].some(unsupportedIntent)) {
      return badRequestMessage("Unsupported connector network intent");
    }

    if (
      bodyResult.data.networkAdmission &&
      !bodyResult.data.matchedFirewall?.customConnectorId
    ) {
      return badRequestMessage(
        "Network admission requires a matched custom connector",
      );
    }
    if (bodyResult.data.networkAdmission) {
      const matched = bodyResult.data.matchedFirewall;
      const request = bodyResult.data.networkRequest;
      if (
        !matched?.customConnectorId ||
        !request ||
        Object.keys(bodyResult.data.authHeaders).length !== 0 ||
        bodyResult.data.authBase !== undefined ||
        bodyResult.data.authQuery !== undefined ||
        bodyResult.data.authAwsSigv4 !== undefined
      ) {
        return badRequestMessage(
          "Network-only admission requires a target, intent and empty application auth",
        );
      }
      return await set(
        admitCustomConnectorNetworkRequest$,
        {
          auth,
          request,
          matched: { ...matched, customConnectorId: matched.customConnectorId },
        },
        signal,
      );
    }
    const billableCacheExpiry = await set(
      resolveBillableFirewallCacheExpiry$,
      { auth, body: bodyResult.data },
      signal,
    );
    const prepared = await set(
      prepareFirewallAuthResponse$,
      auth,
      bodyResult.data,
      billableCacheExpiry,
      signal,
    );
    signal.throwIfAborted();
    return await set(
      admitPreparedFirewallAuthResponse$,
      {
        auth,
        body: bodyResult.data,
        response: prepared,
      },
      signal,
    );
  },
);

export const webhooksAgentFirewallAuthRoutes: readonly RouteEntry[] = [
  {
    route: runWebhookContract.firewallAuth,
    handler: firewallAuthRoute$,
  },
];
