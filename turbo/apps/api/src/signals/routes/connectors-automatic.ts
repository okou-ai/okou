import {
  confirmConnectorAuthorization$,
  delegatedConnectorSource$,
} from "../services/connector-oauth-confirmation.service";
import { boundConnectorRedirect$ } from "../services/connector-oauth-return.service";
import {
  connectorStartUrl,
  connectorCallbackResultUrl,
  connectorNativeDirectCallbackUrl,
} from "../services/connector-native-return";
import { command } from "ccstate";
import {
  prepareConnectorBinding$,
  setConnectorProofCookie$,
} from "../services/connector-oauth-binding.service";
import { builtinConnectorAutomaticContract } from "@okouai/api-contracts/contracts/connectors";
import type { ConnectorOauthCallbackResult } from "@okouai/api-contracts/contracts/connectors-slug-callback";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  badRequestMessage,
  conflict,
  providerUnavailable,
  resourceUnavailable,
} from "../../lib/error";
import { connectorOAuthRedirectResponse } from "../../lib/connector-oauth-state";
import { readConnectorResolver$ } from "../services/connector-action-resolver.service";
import {
  claimLegacyAutomatic$,
  completeBuiltinConnectorAutomatic$,
  startBuiltinConnectorAutomatic$,
  type AutomaticCallback,
} from "../services/builtin-connector-automatic-oauth.service";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import { publishBuiltinConnectorInvalidationAfterCommit$ } from "../services/connector-client-invalidation.service";
import {
  builtinConnectorAutomaticOAuthRedirectUri,
  okouMcpOAuthClientMetadata,
  okouMcpOAuthDynamicClientMetadata,
} from "../services/mcp-oauth-client-metadata.service";

type AutomaticFailureReason =
  | "invalid-account"
  | "stale-contract"
  | "invalid-state"
  | "oauth-failed"
  | "unsafe"
  | "temporary"
  | "incompatible";

function failureMessage(reason: AutomaticFailureReason): string {
  switch (reason) {
    case "invalid-account": {
      return "Connector account is unavailable or changed";
    }
    case "stale-contract": {
      return "Connector authentication changed; please connect again";
    }
    case "invalid-state": {
      return "Authorization attempt expired or is invalid; please try again";
    }
    case "oauth-failed": {
      return "Connector authorization failed; please try again";
    }
    case "unsafe": {
      return "Connector authorization endpoint is not allowed";
    }
    case "temporary": {
      return "Connector authorization is temporarily unavailable";
    }
    case "incompatible": {
      return "Connector authentication is not supported";
    }
  }
}

function failureResponse(reason: AutomaticFailureReason) {
  const message = failureMessage(reason);
  switch (reason) {
    case "invalid-account":
    case "stale-contract":
    case "incompatible": {
      return conflict(message);
    }
    case "temporary": {
      return providerUnavailable(message);
    }
    case "invalid-state":
    case "oauth-failed":
    case "unsafe": {
      return badRequestMessage(message);
    }
  }
}

const startBuiltinAutomaticInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(builtinConnectorAutomaticContract.start));
    const body = await get(
      bodyResultOf(builtinConnectorAutomaticContract.start),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const resolver = await set(readConnectorResolver$, [params.connectorSlug]);
    signal.throwIfAborted();
    const resolved = resolver.resolveNewActionMethod({
      connectorSlug: params.connectorSlug,
      authMethodId: body.data.authMethod,
      expectedGrantKind: "automatic",
    });
    if (!resolved.ok) {
      if (
        resolved.reason === "hidden_auth_method" ||
        resolved.reason === "missing_executable_capability"
      ) {
        return resourceUnavailable("Connector authentication is unavailable");
      }
      return badRequestMessage(
        "Connector automatic auth method is unavailable",
      );
    }

    const request = get(request$).raw;
    const { completion } = body.data;
    if (completion?.mode === "web" && completion.confirmationId) {
      return set(
        confirmConnectorAuthorization$,
        {
          id: completion.confirmationId,
          family: "automatic",
          authMethod: resolved.authMethodId,
          target: { slug: params.connectorSlug },
          account: body.data.account,
        },
        signal,
      );
    }
    const source = completion
      ? undefined
      : await get(delegatedConnectorSource$);
    signal.throwIfAborted();
    const binding = set(prepareConnectorBinding$, {
      completion: body.data.completion,
      family: "automatic",
      nativeCallback: body.data.nativeCallback,
    });
    if (!binding.ok) {
      return binding.response;
    }
    const completionBinding = source
      ? ({ family: "automatic", mode: "confirmation", source } as const)
      : binding.binding;
    const result = await set(
      startBuiltinConnectorAutomatic$,
      {
        completionBinding,
        orgId: auth.orgId,
        userId: auth.userId,
        resolved,
        account: body.data.account,
        nativeCallback: body.data.nativeCallback,
        redirectUri: builtinConnectorAutomaticOAuthRedirectUri(request),
        cimdClientId: okouMcpOAuthClientMetadata(request).client_id,
        dcrClientMetadata: okouMcpOAuthDynamicClientMetadata(
          request,
          "builtin",
        ),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "error") {
      return failureResponse(result.reason);
    }
    if (result.kind === "authorization") {
      set(setConnectorProofCookie$, result.oauthAttemptId, binding.cookie);
      return {
        status: 200 as const,
        body: {
          result: "authorization" as const,
          authorizationUrl: connectorStartUrl(
            result.oauthAttemptId,
            result.authorizationUrl,
            completionBinding,
          ),
          oauthAttemptId: result.oauthAttemptId,
          nativeCallbackUrl: result.nativeCallbackUrl,
          connectionId:
            body.data.account.intent === "reconnect"
              ? body.data.account.connectionId
              : undefined,
        },
      };
    }
    return {
      status: 200 as const,
      body: {
        result: "connected" as const,
        connectionId: result.connectionId,
      },
    };
  },
);

export const completeBuiltinAutomatic$ = command(
  async (
    { set },
    callback: AutomaticCallback,
    signal: AbortSignal,
  ): Promise<ConnectorOauthCallbackResult> => {
    const completed = await set(
      completeBuiltinConnectorAutomatic$,
      callback,
      signal,
    );
    signal.throwIfAborted();
    if (completed.kind === "error") {
      return {
        status: "error",
        message: failureMessage(completed.reason),
        nativeAppReturn: completed.nativeAppReturn,
      };
    }
    await set(
      recordConnectorOAuthCompletion$,
      {
        attemptId: completed.oauthAttemptId,
        connectionId: completed.connectionId,
        orgId: completed.orgId,
        userId: completed.userId,
      },
      signal,
    );
    // The account notification can precede this attempt's completion receipt.
    // Wake its OAuth owner again now that the receipt can be read.
    await set(
      publishBuiltinConnectorInvalidationAfterCommit$,
      {
        orgId: completed.orgId,
        userId: completed.userId,
        connectorSlug: completed.connectorSlug,
      },
      signal,
    );
    return {
      status: "success",
      username: null,
      nativeAppReturn: completed.nativeAppReturn,
    };
  },
);

const callbackBuiltinAutomatic$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const query = get(queryOf(builtinConnectorAutomaticContract.callback));
    const redirect = await set(
      boundConnectorRedirect$,
      { target: { kind: "automatic" }, query },
      signal,
    );
    if (redirect) {
      return redirect;
    }
    const callback = await set(
      claimLegacyAutomatic$,
      query,
      builtinConnectorAutomaticOAuthRedirectUri(get(request$).raw),
      signal,
    );
    const result: ConnectorOauthCallbackResult =
      callback?.kind === "automatic"
        ? await set(completeBuiltinAutomatic$, callback, signal)
        : {
            status: "error",
            message: callback
              ? failureMessage(callback.reason)
              : "Missing authorization state",
            nativeAppReturn: callback?.nativeAppReturn,
          };
    signal.throwIfAborted();
    if (query.responseMode === "json") {
      set(setResHeader$, "Cache-Control", "no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      return { status: 200 as const, body: result };
    }
    const connectorSlug =
      callback?.kind === "automatic"
        ? callback.stored.connectorSlug
        : (callback?.connectorSlug ?? "automatic");
    const response = connectorOAuthRedirectResponse(
      connectorNativeDirectCallbackUrl(result) ??
        connectorCallbackResultUrl(connectorSlug, result),
    );
    response.headers.set("Cache-Control", "no-store");
    response.headers.set("Referrer-Policy", "no-referrer");
    return response;
  },
);

export const builtinConnectorsAutomaticRoutes: readonly RouteEntry[] = [
  {
    route: builtinConnectorAutomaticContract.start,
    handler: authRoute(
      {
        requireOrganization: true,
        reverify: "connectorAuthorization",
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      startBuiltinAutomaticInner$,
    ),
  },
  {
    route: builtinConnectorAutomaticContract.callback,
    handler: callbackBuiltinAutomatic$,
  },
];
