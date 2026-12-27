import { command } from "ccstate";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { badRequestMessage } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { validBoundAutomaticReturn } from "../services/builtin-connector-automatic-oauth.service";
import {
  stageConnectorReturn$,
  verifyConnectorReturn$,
} from "../services/connector-oauth-return.service";
import { clearConnectorProofCookie$ } from "../services/connector-oauth-binding.service";
import { claimBoundOAuthAttempt$ } from "../services/connector-oauth-state.service";
import { builtinConnectorAutomaticOAuthRedirectUri } from "../services/mcp-oauth-client-metadata.service";
import { completeBuiltinAutomatic$ } from "./connectors-automatic";
import {
  finishBoundBuiltin$,
  validBoundAuthCodeReturn,
  validBoundOpenIdReturn,
} from "./connectors-slug-callback";
import {
  finishBoundCustom$,
  validBoundCustomReturn,
} from "./custom-connectors-oauth2";

const privateResponse$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  set(setResHeader$, "Referrer-Policy", "no-referrer");
});

function invalidReturn() {
  return badRequestMessage("Invalid or expired connector authorization");
}

const submitReturn$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(privateResponse$);
  const body = await get(
    bodyResultOf(connectorOAuthCompletionContract.submitReturn),
  );
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(stageConnectorReturn$, body.data, signal);
  return result ? { status: 200 as const, body: result } : invalidReturn();
});

const complete$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(privateResponse$);
  const body = await get(
    bodyResultOf(connectorOAuthCompletionContract.complete),
  );
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const verified = await set(verifyConnectorReturn$, body.data, signal);
  if (!verified) {
    return invalidReturn();
  }
  const { query, claim } = verified;
  const { stored, binding } = claim;
  if (stored.connectorSlug === null) {
    if (
      binding.family !== "custom" ||
      !validBoundCustomReturn(stored, query, get(request$).raw)
    ) {
      return invalidReturn();
    }
  } else if (
    binding.family === "custom" ||
    (binding.family === "builtin" &&
      !validBoundAuthCodeReturn(stored, query)) ||
    (binding.family === "openid" && !validBoundOpenIdReturn(stored, query)) ||
    (binding.family === "automatic" &&
      !validBoundAutomaticReturn(
        stored,
        builtinConnectorAutomaticOAuthRedirectUri(get(request$).raw),
        query.iss,
      ))
  ) {
    return invalidReturn();
  }
  if (!(await set(claimBoundOAuthAttempt$, claim, signal))) {
    return invalidReturn();
  }
  if (binding.mode === "web") {
    set(clearConnectorProofCookie$, stored.id);
  }
  if (query.error || query["openid.mode"] === "cancel") {
    return {
      status: 200 as const,
      body: {
        status: "error" as const,
        message: "Connector authorization cancelled",
      },
    };
  }
  if (stored.connectorSlug === null) {
    return {
      status: 200 as const,
      body: await set(finishBoundCustom$, stored, query, signal),
    };
  }
  if (binding.family === "automatic") {
    const completed = await set(
      completeBuiltinAutomatic$,
      query,
      stored,
      signal,
    );
    return { status: 200 as const, body: completed.result };
  }
  return {
    status: 200 as const,
    body: await set(finishBoundBuiltin$, stored, query, signal),
  };
});

const requestBodyPolicy = Object.freeze({
  maxBytes: 24 * 1024,
  tooLargeMessage: "Connector authorization result is too large",
});
export const connectorOAuthCompletionRoutes: readonly RouteEntry[] = [
  {
    route: connectorOAuthCompletionContract.submitReturn,
    requestBodyPolicy,
    handler: submitReturn$,
  },
  {
    route: connectorOAuthCompletionContract.complete,
    requestBodyPolicy,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      complete$,
    ),
  },
];
