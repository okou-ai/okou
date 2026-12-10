import { trace } from "@opentelemetry/api";
import { desktopUpgradeRequired } from "../../lib/desktop-compatibility";
import { logger } from "../../lib/log";
import { command, type Command } from "ccstate";
import { computerUseSessionHostsContract as contract } from "@okouai/api-contracts/contracts/computer-use";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import {
  computerUseHostChannelName,
  computerUseCommandsChangedEvent,
} from "@okouai/api-contracts/contracts/realtime";

import { conflict, notFound, providerUnavailable } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import {
  organizationAuthContext$,
  requiredAuthContext$,
  setAuthContext$,
} from "../auth/auth-context";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { authorization$, setResHeader$ } from "../context/hono";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import {
  createComputerUseHostRealtimeToken,
  publishUserSignal,
} from "../external/realtime";
import {
  isGatewayHostCredential,
  resolveComputerUseHost$,
  resolveGatewayHostByCredential$,
  type ComputerUseSessionIdentity,
  type GatewayHostIdentity,
} from "../services/computer-use-host-auth.service";
import { settle } from "../utils";
import type { RouteEntry } from "../route-entry";
import {
  enrollGatewayComputerUseHost$,
  startComputerUseHost$,
  startGatewayComputerUseHost$,
  revokeGatewayComputerUseHost$,
  waitForComputerUseHostCommands$,
  heartbeatComputerUseHost$,
  stopComputerUseHost$,
  claimNextComputerUseHostCommand$,
  completeComputerUseHostCommand$,
} from "../services/computer-use.service";
import {
  listHostWorkspaceTargets$,
  syncHostPersonalSkills$,
  syncWorkspaceSkills$,
} from "../services/workspace.service";

const GATEWAY_HOST_OAUTH_SCOPE = "okou:gateway:host";

const invalidSession = Object.freeze({
  status: 401 as const,
  body: {
    error: {
      code: "UNAUTHORIZED",
      message: "A valid Clerk session or gateway credential is required",
    },
  },
});
const forbiddenHost = Object.freeze({
  status: 403 as const,
  body: {
    error: {
      code: "FORBIDDEN",
      message: "Gateway credential is not authorized for this host",
    },
  },
});
const L = logger("ComputerUseConnection");
const invalidConnection = Object.freeze(
  createErrorResponse(
    "HOST_CONNECTION_INVALID",
    "Computer-use host connection is no longer authorized",
  ),
);

type HostRouteAuth =
  | {
      readonly kind: "session";
      readonly identity: ComputerUseSessionIdentity;
    }
  | {
      readonly kind: "gateway";
      readonly identity: GatewayHostIdentity;
    };

function extractBearerToken(header: string | undefined): string | null {
  if (!header?.startsWith("Bearer ")) {
    return null;
  }
  const token = header.substring(7).trim();
  return token.length > 0 ? token : null;
}

const resolveHostRouteAuth$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<
    | { readonly ok: true; readonly auth: HostRouteAuth }
    | {
        readonly ok: false;
        readonly response:
          | typeof invalidSession
          | {
              readonly status: 400 | 401 | 403 | 503;
              readonly body: {
                readonly error: {
                  readonly message: string;
                  readonly code: string;
                };
              };
            };
      }
  > => {
    const bearer = extractBearerToken(get(authorization$));
    if (bearer && isGatewayHostCredential(bearer)) {
      const gateway = await set(
        resolveGatewayHostByCredential$,
        bearer,
        signal,
      );
      signal.throwIfAborted();
      if (!gateway) {
        return { ok: false, response: invalidSession };
      }
      return {
        ok: true,
        auth: { kind: "gateway", identity: gateway },
      };
    }

    const result = await set(
      requiredAuthContext$,
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in result) {
      return { ok: false, response: result };
    }
    if (result.tokenType !== "session") {
      return {
        ok: false,
        response: {
          status: 403 as const,
          body: {
            error: {
              message:
                "This endpoint does not accept the provided credential type",
              code: "FORBIDDEN",
            },
          },
        },
      };
    }
    if (!result.sessionId || !result.orgId) {
      return { ok: false, response: invalidSession };
    }
    set(setAuthContext$, result);
    return {
      ok: true,
      auth: {
        kind: "session",
        identity: {
          userId: result.userId,
          orgId: result.orgId,
          sessionId: result.sessionId,
        },
      },
    };
  },
);

function hostRoute<T>(
  handler$: Command<Promise<T>, [HostRouteAuth, AbortSignal]>,
) {
  return command(async ({ set }, signal: AbortSignal) => {
    const authResult = await set(resolveHostRouteAuth$, signal);
    if (!authResult.ok) {
      return authResult.response;
    }
    const result = await settle(set(handler$, authResult.auth, signal), signal);
    if (result.ok) {
      return result.value;
    }
    const rateLimit = clerkRateLimit(result.error);
    if (rateLimit) {
      set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
      return {
        status: 429 as const,
        body: {
          error: {
            code: "TOO_MANY_REQUESTS" as const,
            message: "Authentication provider is rate limited",
          },
        },
      };
    }
    if (clerkReadUnavailable(result.error)) {
      return providerUnavailable(
        "Authentication provider is temporarily unavailable",
      );
    }
    throw result.error;
  });
}

function enrollRoute<T>(handler$: Command<Promise<T>, [AbortSignal]>) {
  return authRoute(
    {
      requireOrganization: true,
      missingOrganizationStatus: 401,
      accept: ["oauth"],
      oauthScope: GATEWAY_HOST_OAUTH_SCOPE,
    },
    command(async ({ set }, signal: AbortSignal) => {
      const result = await settle(set(handler$, signal), signal);
      if (result.ok) {
        return result.value;
      }
      const rateLimit = clerkRateLimit(result.error);
      if (rateLimit) {
        set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
        return {
          status: 429 as const,
          body: {
            error: {
              code: "TOO_MANY_REQUESTS" as const,
              message: "Authentication provider is rate limited",
            },
          },
        };
      }
      if (clerkReadUnavailable(result.error)) {
        return providerUnavailable(
          "Authentication provider is temporarily unavailable",
        );
      }
      throw result.error;
    }),
  );
}

function gatewayHostMismatch(auth: HostRouteAuth, hostId: string): boolean {
  return auth.kind === "gateway" && auth.identity.boundHostId !== hostId;
}

const enrollBody$ = bodyResultOf(contract.enroll);
const enroll$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "oauth") {
    return invalidSession;
  }
  const body = await get(enrollBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(
    enrollGatewayComputerUseHost$,
    {
      ...body.data,
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
  if (result.status === "upgrade_required") {
    return desktopUpgradeRequired(result.minimumSupportedVersion);
  }
  if (result.status === "invalid_session") {
    return invalidSession;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: {
      hostId: result.hostId,
      hostCredential: result.hostCredential,
    },
  };
});

const registerBody$ = bodyResultOf(contract.register);
const register$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const body = await get(registerBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result =
      auth.kind === "gateway"
        ? await set(
            startGatewayComputerUseHost$,
            {
              ...body.data,
              hostId: auth.identity.boundHostId,
              userId: auth.identity.userId,
              orgId: auth.identity.orgId,
              credentialHash: auth.identity.credentialHash,
            },
            signal,
          )
        : await set(
            startComputerUseHost$,
            { ...body.data, ...auth.identity },
            signal,
          );
    if (result.status === "upgrade_required") {
      return desktopUpgradeRequired(result.minimumSupportedVersion);
    }
    if (result.status === "invalid_session") {
      return invalidSession;
    }
    return {
      status: 200 as const,
      body: {
        hostId: result.hostId,
        ...(result.livenessMode !== "heartbeat"
          ? { livenessMode: "presence" as const }
          : {}),
        ...(result.livenessMode === "presence-only"
          ? { presenceOnly: true }
          : {}),
        connectionGeneration: result.connectionGeneration,
        commandNotifications: {
          channelName: computerUseHostChannelName(
            auth.identity.userId,
            auth.identity.orgId,
            result.hostId,
            result.connectionGeneration,
          ),
          eventName: computerUseCommandsChangedEvent,
        },
      },
    };
  },
);

const heartbeatBody$ = bodyResultOf(contract.heartbeat);
const heartbeatParams$ = pathParamsOf(contract.heartbeat);
const heartbeat$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(heartbeatParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(heartbeatBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      heartbeatComputerUseHost$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: {
        ok: true as const,
        hostId: result.hostId,
        hasPendingCommands: result.hasPendingCommands,
      },
    };
  },
);

const waitBody$ = bodyResultOf(contract.wait);
const waitParams$ = pathParamsOf(contract.wait);
const wait$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(waitParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(waitBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      waitForComputerUseHostCommands$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: { hasPendingCommands: result.hasPendingCommands },
    };
  },
);

const stateBody$ = bodyResultOf(contract.state);
const stateParams$ = pathParamsOf(contract.state);
const state$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(stateParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(stateBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      heartbeatComputerUseHost$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    await publishUserSignal([auth.identity.userId], "computerUseHostsChanged");
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        ok: true as const,
        hostId: result.hostId,
        hasPendingCommands: result.hasPendingCommands,
      },
    };
  },
);

const realtimeTokenBody$ = bodyResultOf(contract.realtimeToken);
const realtimeTokenParams$ = pathParamsOf(contract.realtimeToken);
const realtimeToken$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(realtimeTokenParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(realtimeTokenBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const authority = { ...params, ...body.data, ...auth.identity };
    if (!(await set(resolveComputerUseHost$, authority, signal))) {
      return invalidConnection;
    }
    const token = await createComputerUseHostRealtimeToken(authority, signal);
    return { status: 200 as const, body: token };
  },
);

const connectionEventBody$ = bodyResultOf(contract.connectionEvent);
const connectionEventParams$ = pathParamsOf(contract.connectionEvent);
const connectionEvent$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(connectionEventParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(connectionEventBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const authority = {
      ...params,
      ...auth.identity,
      connectionGeneration: body.data.connectionGeneration,
    };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (!host) {
      return invalidConnection;
    }
    const span = trace
      .getTracer("computer-use")
      .startSpan("computer_use.notification.transition", {
        attributes: {
          "computer_use.host_id": host.id,
          "computer_use.connection_generation": host.connectionGeneration,
          "computer_use.app_version": host.appVersion,
          "computer_use.liveness_mode": host.livenessMode,
          "computer_use.notification.event": body.data.event,
          ...(body.data.reasonCode === undefined
            ? {}
            : {
                "computer_use.notification.reason_code": body.data.reasonCode,
              }),
        },
      });
    span.end();
    L.debug("Desktop notification connection transition", {
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      appVersion: host.appVersion,
      mode: host.livenessMode,
      source: "desktop_sdk",
      event: body.data.event,
      reasonCode: body.data.reasonCode,
    });
    return { status: 204 as const, body: undefined };
  },
);

const stopBody$ = bodyResultOf(contract.stop);
const stopParams$ = pathParamsOf(contract.stop);
const stop$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(stopParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(stopBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      stopComputerUseHost$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: { ok: true as const, hostId: result.hostId },
    };
  },
);

const revokeBody$ = bodyResultOf(contract.revoke);
const revokeParams$ = pathParamsOf(contract.revoke);
const revoke$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(revokeParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(revokeBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      revokeGatewayComputerUseHost$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
        ...(auth.kind === "gateway"
          ? { credentialHash: auth.identity.credentialHash }
          : { sessionId: auth.identity.sessionId }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: { ok: true as const, hostId: result.hostId },
    };
  },
);

const nextBody$ = bodyResultOf(contract.next);
const nextParams$ = pathParamsOf(contract.next);
const next$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(nextParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(nextBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      claimNextComputerUseHostCommand$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "upgrade_required") {
      return desktopUpgradeRequired(result.minimumSupportedVersion);
    }
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return result.status === "idle"
      ? { status: 200 as const, body: { status: "idle" as const } }
      : {
          status: 200 as const,
          body: { status: "command" as const, command: result.command },
        };
  },
);

const completeBody$ = bodyResultOf(contract.complete);
const completeParams$ = pathParamsOf(contract.complete);
const complete$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(completeParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(completeBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      completeComputerUseHostCommand$,
      { ...params, ...body.data, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    if (result.status === "not_found") {
      return notFound("Computer-use command not found");
    }
    if (result.status === "not_running") {
      return conflict("Computer-use command is not running");
    }
    return { status: 200 as const, body: { ok: true as const } };
  },
);

const workspacesParams$ = pathParamsOf(contract.workspaces);
const hostWorkspaces$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const params = get(workspacesParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const result = await set(
      listHostWorkspaceTargets$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Computer-use host not found");
    }
    return {
      status: 200 as const,
      body: {
        personalSkillsHash: result.personalSkillsHash,
        workspaces: [...result.workspaces],
      },
    };
  },
);

const syncPersonalSkillsParams$ = pathParamsOf(contract.syncPersonalSkills);
const syncPersonalSkillsBody$ = bodyResultOf(contract.syncPersonalSkills);
const syncPersonalSkills$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(syncPersonalSkillsParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(syncPersonalSkillsBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const host = await set(
      resolveComputerUseHost$,
      {
        ...params,
        connectionGeneration: body.data.connectionGeneration,
        ...auth.identity,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!host) {
      return invalidConnection;
    }
    const result = await set(
      syncHostPersonalSkills$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
        skillsHash: body.data.skillsHash,
        skills: body.data.skills,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Computer-use host not found");
    }
    return {
      status: 200 as const,
      body: { changed: result.changed, revision: result.revision },
    };
  },
);

const syncWorkspaceSkillsParams$ = pathParamsOf(contract.syncWorkspaceSkills);
const syncWorkspaceSkillsBody$ = bodyResultOf(contract.syncWorkspaceSkills);
const syncWorkspaceSkillsRoute$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = get(syncWorkspaceSkillsParams$);
    if (gatewayHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await get(syncWorkspaceSkillsBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const host = await set(
      resolveComputerUseHost$,
      {
        hostId: params.hostId,
        connectionGeneration: body.data.connectionGeneration,
        ...auth.identity,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!host) {
      return invalidConnection;
    }
    const result = await set(
      syncWorkspaceSkills$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
        workspaceId: params.workspaceId,
        skillsHash: body.data.skillsHash,
        skills: body.data.skills,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Workspace not found");
    }
    return {
      status: 200 as const,
      body: { changed: result.changed, revision: result.revision },
    };
  },
);

export const computerUseSessionHostRoutes: readonly RouteEntry[] = [
  { route: contract.enroll, handler: enrollRoute(enroll$) },
  { route: contract.register, handler: hostRoute(register$) },
  { route: contract.heartbeat, handler: hostRoute(heartbeat$) },
  { route: contract.wait, handler: hostRoute(wait$) },
  { route: contract.state, handler: hostRoute(state$) },
  { route: contract.realtimeToken, handler: hostRoute(realtimeToken$) },
  { route: contract.connectionEvent, handler: hostRoute(connectionEvent$) },
  { route: contract.stop, handler: hostRoute(stop$) },
  { route: contract.revoke, handler: hostRoute(revoke$) },
  {
    route: contract.next,
    handler: hostRoute(next$),
  },
  { route: contract.complete, handler: hostRoute(complete$) },
  { route: contract.workspaces, handler: hostRoute(hostWorkspaces$) },
  {
    route: contract.syncPersonalSkills,
    handler: hostRoute(syncPersonalSkills$),
  },
  {
    route: contract.syncWorkspaceSkills,
    handler: hostRoute(syncWorkspaceSkillsRoute$),
  },
];
