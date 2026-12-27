import { command } from "ccstate";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { badRequestMessage, conflict } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { parseBoundAutomaticReturn } from "../services/builtin-connector-automatic-oauth.service";
import {
  type ConnectorProviderQuery,
  stageConnectorReturn$,
  verifyConnectorReturn$,
} from "../services/connector-oauth-return.service";
import { connectorHttpsReturn } from "../services/connector-native-return";
import { clearConnectorProofCookie$ } from "../services/connector-oauth-binding.service";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import {
  claimBoundOAuthAttempt$,
  getConnectorOAuthStateStatus$,
  type StoredBuiltinOAuthState,
  type StoredCustomConnectorOAuthState,
} from "../services/connector-oauth-state.service";
import { builtinConnectorAutomaticOAuthRedirectUri } from "../services/mcp-oauth-client-metadata.service";
import { completeBuiltinAutomatic$ } from "./connectors-automatic";
import {
  finishBoundBuiltin$,
  parseBoundBuiltinReturn,
} from "./connectors-slug-callback";
import {
  finishBoundCustom$,
  parseBoundCustomReturn,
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
  const { target, query } = body.data;
  // Only a live pre-upgrade attempt can use the old JSON callback (#60266).
  if (result === undefined && query.state && target.kind !== "automatic") {
    const status = await set(
      getConnectorOAuthStateStatus$,
      { state: query.state, target, unboundOnly: true },
      signal,
    );
    if (status.kind === "usable") {
      return conflict("Use the original connector callback");
    }
  }
  return result ? { status: 200 as const, body: result } : invalidReturn();
});

// Prepare the entire grant locally. Only the winning request below may use
// it to contact the provider or write a connection.
function parseBoundReturn(
  stored: StoredBuiltinOAuthState | StoredCustomConnectorOAuthState,
  family: ConnectorOAuthBinding["family"],
  query: ConnectorProviderQuery,
  request: Request,
) {
  if (stored.connectorSlug === null) {
    return family === "custom"
      ? parseBoundCustomReturn(stored, query, request)
      : null;
  }
  if (family === "custom") {
    return null;
  }
  if (family === "automatic") {
    return parseBoundAutomaticReturn(
      stored,
      builtinConnectorAutomaticOAuthRedirectUri(request),
      query,
    );
  }
  return parseBoundBuiltinReturn(stored, family, query);
}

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
  const callback = parseBoundReturn(
    stored,
    binding.family,
    query,
    get(request$).raw,
  );
  if (!callback || !(await set(claimBoundOAuthAttempt$, claim, signal))) {
    return invalidReturn();
  }
  if (binding.mode === "web") {
    set(clearConnectorProofCookie$, stored.id);
  }
  switch (callback.kind) {
    case "cancelled": {
      return {
        status: 200 as const,
        body: {
          status: "error" as const,
          message: "Connector authorization cancelled",
          // A browser confirming for the pinned iOS app must also return on denial.
          nativeAppReturn:
            binding.mode === "web" ? connectorHttpsReturn(stored) : undefined,
        },
      };
    }
    case "custom": {
      return {
        status: 200 as const,
        body: await set(finishBoundCustom$, callback, signal),
      };
    }
    case "automatic": {
      return {
        status: 200 as const,
        body: await set(completeBuiltinAutomatic$, callback, signal),
      };
    }
    case "builtin": {
      return {
        status: 200 as const,
        body: await set(finishBoundBuiltin$, callback, signal),
      };
    }
  }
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
