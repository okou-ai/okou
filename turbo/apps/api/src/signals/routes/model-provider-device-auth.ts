import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES } from "@okouai/api-contracts/validators/antigravity-device-auth";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { connectedPersonalAccounts } from "../services/model-provider-account.service";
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
  deviceProviders,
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

const deviceAuthOptions = {
  "claude-code": modelProviderWriteAuth,
  codex: modelProviderWriteAuth,
  antigravity: modelProviderWriteAuth,
  grok: { ...modelProviderWriteAuth, accept: ["session"] },
} as const;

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

const addSwitches: Readonly<Partial<Record<DeviceProvider, FeatureSwitchKey>>> =
  {
    grok: FeatureSwitchKey.GrokSubscription,
  } as const;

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
    const feature = addSwitches[provider];
    if (mode === "reconnect") {
      if (!modelProviderId) {
        return badRequestMessage("modelProviderId is required for reconnect");
      }
      // Check before contacting the issuer. Publication checks again because
      // another session may disconnect or replace the account during approval.
      const [target] = await get(db$)
        .select({ id: modelProviderAccounts.id })
        .from(modelProviderAccounts)
        .where(
          and(
            connectedPersonalAccounts({ orgId, userId }, modelProviderId),
            eq(
              modelProviderAccounts.type,
              deviceProviders[provider].connectorType,
            ),
          ),
        );
      signal.throwIfAborted();
      if (!target) {
        return badRequestMessage("Invalid reconnect account");
      }
    } else if (feature) {
      const switches = await set(
        loadUserFeatureSwitchContext$,
        orgId,
        userId,
        signal,
      );
      if (!isFeatureEnabled(feature, switches)) {
        return notFound("Resource not found");
      }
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
    handler: authRoute(deviceAuthOptions[provider], start$),
  };
}

function completeRoute(provider: DeviceProvider): RouteEntry {
  const complete$ = command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    let input: DeviceCompletion;
    if (provider === "codex" || provider === "grok") {
      const body = await get(bodyResultOf(contracts[provider].complete));
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      const { sessionToken } = body.data;
      if (provider === "grok") {
        return await set(
          completeGrokDeviceAuth$,
          { orgId, userId },
          sessionToken,
          signal,
        );
      }
      input = { provider, sessionToken };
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
    handler: authRoute(deviceAuthOptions[provider], complete$),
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
    handler: authRoute(deviceAuthOptions[provider], cancel$),
  };
}

function deviceAuthRoutes(provider: DeviceProvider): readonly RouteEntry[] {
  return [startRoute(provider), completeRoute(provider), cancelRoute(provider)];
}

export const antigravityDeviceAuthRoutes = deviceAuthRoutes("antigravity");
export const claudeCodeDeviceAuthRoutes = deviceAuthRoutes("claude-code");
export const codexDeviceAuthRoutes = deviceAuthRoutes("codex");
export const grokDeviceAuthRoutes = deviceAuthRoutes("grok");
