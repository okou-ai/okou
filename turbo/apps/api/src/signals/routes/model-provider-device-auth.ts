import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES } from "@okouai/api-contracts/validators/antigravity-device-auth";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";

import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { publishPersonalModelProvidersChangedSafely$ } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import { resetDisconnectedMemberModelSelection } from "../services/member-subscription-models.service";
import {
  activateAccountRow$,
  disconnectPersonalModelProviderAccounts$,
} from "../services/model-provider-account.service";
import {
  startGrokDeviceAuth$,
  completeGrokDeviceAuth$,
} from "../services/grok-device-auth.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import {
  type DeviceCompletion,
  startDeviceAuth$,
  completeDeviceAuth$,
} from "../services/model-provider-device-auth.service";
import {
  cancelDeviceSession$,
  type DeviceAuthFailure,
  type DeviceProvider,
} from "../services/model-provider-device-session.service";

const contracts = {
  "claude-code": claudeCodeDeviceAuthContract,
  codex: codexDeviceAuthContract,
  grok: grokDeviceAuthContract,
  antigravity: antigravityDeviceAuthContract,
} as const;

const modelProviderWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const grokAuth = { ...modelProviderWriteAuth, accept: ["session"] } as const;

function deviceAuthFailure(
  provider: Exclude<DeviceProvider, "grok">,
  failure: DeviceAuthFailure,
) {
  const { message } = failure;
  if (failure.code) {
    return createErrorResponse(failure.code, message);
  }
  const code = {
    "claude-code": "CLAUDE_CODE_DEVICE_AUTH_UNAVAILABLE",
    codex: "CODEX_DEVICE_AUTH_UNAVAILABLE",
    antigravity: ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.UNAVAILABLE,
  }[provider];
  return { status: 503 as const, body: { error: { message, code } } };
}

function startRoute(provider: DeviceProvider): RouteEntry {
  const route = contracts[provider].start;
  const startBody$ = bodyResultOf(route);
  const start$ = command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const body = await get(startBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const { mode, modelProviderId } = body.data;
    if (provider === "grok" && mode !== "reconnect") {
      const featureSwitches = await set(
        loadUserFeatureSwitchContext$,
        orgId,
        userId,
        signal,
      );
      if (
        !isFeatureEnabled(FeatureSwitchKey.GrokSubscription, featureSwitches)
      ) {
        return notFound("Resource not found");
      }
    }
    if (mode === "reconnect" && !modelProviderId) {
      return badRequestMessage("modelProviderId is required for reconnect");
    }
    if (provider === "grok") {
      return await set(
        startGrokDeviceAuth$,
        { orgId, userId },
        { mode, modelProviderId },
        signal,
      );
    }
    const result = await set(
      startDeviceAuth$,
      { orgId, userId, provider },
      { mode, modelProviderId },
      signal,
    );
    signal.throwIfAborted();
    return result.status === "error"
      ? deviceAuthFailure(provider, result)
      : { status: 200 as const, body: result };
  });

  return {
    route,
    handler: authRoute(
      provider === "grok" ? grokAuth : modelProviderWriteAuth,
      start$,
    ),
  };
}

function completeRoute(provider: DeviceProvider): RouteEntry {
  const complete$ = command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    if (provider === "grok") {
      const body = await get(bodyResultOf(grokDeviceAuthContract.complete));
      signal.throwIfAborted();
      return body.ok
        ? await set(
            completeGrokDeviceAuth$,
            { orgId, userId },
            body.data.sessionToken,
            signal,
          )
        : body.response;
    }
    let input: DeviceCompletion;
    if (provider === "codex") {
      const body = await get(bodyResultOf(codexDeviceAuthContract.complete));
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      input = { provider, sessionToken: body.data.sessionToken };
    } else {
      const body = await get(bodyResultOf(contracts[provider].complete));
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      input = {
        provider,
        sessionToken: body.data.sessionToken,
        authorizationCode: body.data.authorizationCode,
      };
    }
    const result = await set(
      completeDeviceAuth$,
      { orgId, userId },
      input,
      signal,
    );
    signal.throwIfAborted();
    switch (result.status) {
      case "complete":
      case "pending": {
        return { status: 200 as const, body: result };
      }
      case "expired":
      case "invalid_token": {
        return badRequestMessage(result.message);
      }
      case "session_ended": {
        return {
          status: 400 as const,
          body: {
            error: {
              message: result.message,
              code: ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED,
            },
          },
        };
      }
      case "forbidden": {
        return notFound(result.message);
      }
      case "auth_error": {
        return result.response;
      }
      case "error": {
        return deviceAuthFailure(provider, result);
      }
    }
  });

  return {
    route: contracts[provider].complete,
    handler: authRoute(
      provider === "grok" ? grokAuth : modelProviderWriteAuth,
      complete$,
    ),
  };
}

function cancelRoute(provider: DeviceProvider): RouteEntry {
  const route = contracts[provider].cancel;
  const cancelBody$ = bodyResultOf(route);
  const cancel$ = command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const body = await get(cancelBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      cancelDeviceSession$,
      { orgId, userId, provider },
      body.data.sessionToken,
      signal,
    );
    signal.throwIfAborted();
    switch (result.status) {
      case "cancelled": {
        return { status: 200 as const, body: result };
      }
      case "invalid_token": {
        return badRequestMessage(result.message);
      }
      case "forbidden": {
        return notFound(result.message);
      }
    }
  });

  return {
    route,
    handler: authRoute(
      provider === "grok" ? grokAuth : modelProviderWriteAuth,
      cancel$,
    ),
  };
}

function deviceAuthRoutes(provider: DeviceProvider): readonly RouteEntry[] {
  return [startRoute(provider), completeRoute(provider), cancelRoute(provider)];
}

export const antigravityDeviceAuthRoutes = deviceAuthRoutes("antigravity");
export const claudeCodeDeviceAuthRoutes = deviceAuthRoutes("claude-code");
export const codexDeviceAuthRoutes = deviceAuthRoutes("codex");

const activateGrok$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(grokDeviceAuthContract.activate));
  const result = await set(
    activateAccountRow$,
    { orgId, userId, id },
    "grok",
    signal,
  );
  return "status" in result
    ? result
    : { status: 204 as const, body: undefined };
});

const resetMemberModelSelection$ = resetDisconnectedMemberModelSelection(
  organizationAuthContext$,
);

const disconnectGrok$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(grokDeviceAuthContract.disconnect));
  const error = await set(
    disconnectPersonalModelProviderAccounts$,
    { orgId, userId, selection: { kind: "grok", id } },
    signal,
  );
  if (error) {
    return error;
  }
  await set(resetMemberModelSelection$);
  signal.throwIfAborted();
  await set(publishPersonalModelProvidersChangedSafely$, { orgId, userId });
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

export const grokDeviceAuthRoutes: readonly RouteEntry[] = [
  ...deviceAuthRoutes("grok"),
  {
    route: grokDeviceAuthContract.activate,
    handler: authRoute(grokAuth, activateGrok$),
  },
  {
    route: grokDeviceAuthContract.disconnect,
    handler: authRoute(grokAuth, disconnectGrok$),
  },
];
