import { randomUUID } from "node:crypto";

import {
  computerUseAuthorizationRequestsContract,
  computerUseHostsContract,
  computerUseSessionHostsContract,
  type ComputerUseAuthorizationRequestApplyResponse,
  type ComputerUseAuthorizationRequestCreateResponse,
  type ComputerUseAuthorizationRequestResponse,
  type ComputerUseHostListResponse,
} from "@okouai/api-contracts/contracts/computer-use";
import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { desktopShellAuthorizationContract } from "@okouai/api-contracts/contracts/desktop-shell-authorization";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import type { ApiTestUser } from "./api-bdd";
import { createRouteMocks } from "./route-test";
import { computerUseRoutes } from "../../computer-use";
import { computerUseAuthorizationRoutes } from "../../computer-use-authorization";
import { desktopShellAuthorizationRoutes } from "../../desktop-shell-authorization";

interface AuthHeaders {
  readonly authorization?: string;
}

/**
 * Computer-use routes accept either a Clerk session actor or a bearer token
 * (agent run tokens for host discovery / authorization routes). `null` issues
 * an unauthenticated request.
 */
type ComputerUseAuth = ApiTestUser | { readonly bearer: string } | null;

export interface ComputerUseTestConnection {
  readonly actor: ApiTestUser;
  readonly hostId: string;
  readonly connectionGeneration: number;
}

interface ComputerUseHostStartOptions {
  readonly permissions?: {
    readonly accessibility: boolean;
    readonly screenRecording: boolean;
  };
  readonly installationId?: string;
  readonly hostName?: string;
  readonly appVersion?: string;
  readonly osVersion?: string;
  readonly supportedCapabilities?: readonly string[];
  readonly localPort?: number;
}

const DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES = [
  "pipe.direct",
  "directories.pipe",
] as const;

function hostRuntimeBody(options: ComputerUseHostStartOptions = {}) {
  return {
    // Every Desktop registers with its installation; a new one per start
    // unless the test is exercising reactivation of the same installation.
    installationId: options.installationId ?? randomUUID(),
    hostName: options.hostName ?? "BDD Desktop",
    appVersion: options.appVersion ?? "1.6.0",
    osVersion: options.osVersion ?? "macOS 15",
    supportedCapabilities: [
      ...(options.supportedCapabilities ??
        DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES),
    ],
    permissions: options.permissions ?? {
      accessibility: true,
      screenRecording: true,
    },
    ...(options.localPort === undefined
      ? {}
      : { localPort: options.localPort }),
  };
}

export function createComputerUseBddApi(
  context: TestContext,
  run: <T>(operation: () => Promise<T>) => Promise<T> = (operation) => {
    return operation();
  },
) {
  const mocks = createRouteMocks(context);

  function authenticate(auth: ComputerUseAuth): AuthHeaders {
    if (auth === null) {
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      return {};
    }
    if ("bearer" in auth) {
      return { authorization: `Bearer ${auth.bearer}` };
    }
    mocks.clerk.session(auth.userId, auth.orgId, auth.orgRole);
    return { authorization: "Bearer clerk-session" };
  }

  function authenticateHost(actor: ComputerUseAuth): AuthHeaders {
    if (!actor || "bearer" in actor) {
      return authenticate(actor);
    }
    const sessionId = `sess_${actor.userId}`;
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return { ...actor, sessionId };
      },
    });
    context.mocks.clerk.sessions.getSession.mockResolvedValue({
      id: sessionId,
      userId: actor.userId,
      status: "active",
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            organization: { id: actor.orgId ?? "" },
            publicUserData: { userId: actor.userId },
            role: actor.orgRole ?? "org:admin",
          },
        ],
        totalCount: 1,
      },
    );
    return { authorization: "Bearer clerk-session" };
  }

  function hostRequest(connection: ComputerUseTestConnection | null) {
    return {
      headers: authenticateHost(connection?.actor ?? null),
      params: { hostId: connection?.hostId ?? randomUUID() },
      body: { connectionGeneration: connection?.connectionGeneration ?? 1 },
    };
  }

  function hostsClient(signal?: AbortSignal) {
    return setupApp({ context, routes: computerUseRoutes, signal })(
      computerUseHostsContract,
    );
  }

  function sessionHostsClient(signal?: AbortSignal) {
    return setupApp({ context, routes: computerUseRoutes, signal })(
      computerUseSessionHostsContract,
    );
  }

  function authorizationRequestsClient() {
    return setupApp({ context, routes: computerUseAuthorizationRoutes })(
      computerUseAuthorizationRequestsContract,
    );
  }

  return {
    async requestCreatePipe(
      auth: ComputerUseAuth,
      body: { readonly hostId?: string; readonly port: number },
      statuses: readonly (200 | 400 | 401 | 403 | 404 | 409)[] = [200],
    ) {
      return await run(() => {
        return accept(
          setupApp({ context, routes: computerUseRoutes })(
            desktopShellContract,
          ).createPipe({ headers: authenticate(auth), body }),
          statuses,
        );
      });
    },
    async requestDesktopShellAccess(
      auth: ComputerUseAuth,
      reason: string,
      statuses: readonly (200 | 400 | 401 | 403 | 404 | 409 | 410)[] = [200],
    ) {
      return await run(() => {
        return accept(
          setupApp({ context, routes: desktopShellAuthorizationRoutes })(
            desktopShellAuthorizationContract,
          ).create({ headers: authenticate(auth), body: { reason } }),
          statuses,
        );
      });
    },
    async readDesktopShellAccess(
      auth: ComputerUseAuth,
      id: string,
      statuses: readonly (200 | 400 | 401 | 403 | 404 | 409 | 410)[] = [200],
    ) {
      return await run(() => {
        return accept(
          setupApp({ context, routes: desktopShellAuthorizationRoutes })(
            desktopShellAuthorizationContract,
          ).get({ headers: authenticate(auth), params: { id } }),
          statuses,
        );
      });
    },
    async actDesktopShellAccess(
      auth: ComputerUseAuth,
      id: string,
      action: "approve" | "deny" | "revoke",
      statuses: readonly (200 | 400 | 401 | 403 | 404 | 409 | 410)[] = [200],
    ) {
      return await run(() => {
        return accept(
          setupApp({ context, routes: desktopShellAuthorizationRoutes })(
            desktopShellAuthorizationContract,
          )[action]({ headers: authenticate(auth), params: { id }, body: {} }),
          statuses,
        );
      });
    },

    async startComputerUseHost(
      actor: ApiTestUser,
      options: ComputerUseHostStartOptions = {},
    ) {
      return await run(async () => {
        const response = await accept(
          sessionHostsClient().register({
            headers: authenticateHost(actor),
            body: hostRuntimeBody(options),
          }),
          [200],
        );
        return { ...response.body, connection: { ...response.body, actor } };
      });
    },

    async requestStartComputerUseHost(
      actor: ComputerUseAuth,
      statuses: readonly (200 | 401 | 403 | 409)[],
      options: ComputerUseHostStartOptions = {},
      signal?: AbortSignal,
    ) {
      return await run(async () => {
        const response = await accept(
          sessionHostsClient(signal).register({
            headers: authenticateHost(actor),
            body: hostRuntimeBody(options),
          }),
          statuses,
        );
        if (response.status !== 200) {
          return response;
        }
        if (!actor || "bearer" in actor) {
          throw new Error("Expected a Clerk session host owner");
        }
        return {
          ...response,
          body: { ...response.body, connection: { ...response.body, actor } },
        };
      });
    },

    async requestListComputerUseHosts(
      actor: ComputerUseAuth,
      statuses: readonly (200 | 401 | 403)[],
      signal?: AbortSignal,
    ) {
      return await run(async () => {
        return await accept(
          hostsClient(signal).list({ headers: authenticate(actor) }),
          statuses,
        );
      });
    },

    async listComputerUseHosts(
      actor: ComputerUseAuth,
      signal?: AbortSignal,
    ): Promise<ComputerUseHostListResponse> {
      return await run(async () => {
        const response = await accept(
          hostsClient(signal).list({ headers: authenticate(actor) }),
          [200],
        );
        return response.body;
      });
    },

    async heartbeatComputerUseHost(
      connection: ComputerUseTestConnection,
      options: ComputerUseHostStartOptions = {},
    ): Promise<{
      readonly ok: true;
      readonly hostId: string;
      readonly hasPendingCommands: boolean;
    }> {
      return await run(async () => {
        const response = await accept(
          sessionHostsClient().heartbeat({
            ...hostRequest(connection),
            body: {
              ...hostRuntimeBody(options),
              connectionGeneration: connection.connectionGeneration,
            },
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestComputerUseHeartbeat(
      connection: ComputerUseTestConnection | null,
      statuses: readonly (200 | 401 | 409)[],
    ) {
      return await run(async () => {
        return await accept(
          sessionHostsClient().heartbeat({
            ...hostRequest(connection),
            body: {
              ...hostRuntimeBody(),
              connectionGeneration: connection?.connectionGeneration ?? 1,
            },
          }),
          statuses,
        );
      });
    },

    async stopComputerUseHost(
      connection: ComputerUseTestConnection,
    ): Promise<{ readonly ok: true; readonly hostId: string }> {
      return await run(async () => {
        const response = await accept(
          sessionHostsClient().stop({
            ...hostRequest(connection),
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestStopComputerUseHost(
      connection: ComputerUseTestConnection | null,
      statuses: readonly (200 | 401 | 409)[],
    ) {
      return await run(async () => {
        return await accept(
          sessionHostsClient().stop({
            ...hostRequest(connection),
          }),
          statuses,
        );
      });
    },

    async claimNextComputerUseCommand(
      connection: ComputerUseTestConnection,
      supportedCapabilities: readonly string[] = [
        ...DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES,
      ],
    ): Promise<{ readonly status: "idle" }> {
      return await run(async () => {
        const response = await accept(
          sessionHostsClient().next({
            ...hostRequest(connection),
            body: {
              connectionGeneration: connection.connectionGeneration,
              supportedCapabilities: [...supportedCapabilities],
            },
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestClaimNextComputerUseCommand(
      connection: ComputerUseTestConnection | null,
      statuses: readonly (200 | 401 | 409)[],
    ) {
      return await run(async () => {
        return await accept(
          sessionHostsClient().next({
            ...hostRequest(connection),
            body: {
              connectionGeneration: connection?.connectionGeneration ?? 1,
              supportedCapabilities: [
                ...DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES,
              ],
            },
          }),
          statuses,
        );
      });
    },

    async createComputerUseAuthorizationRequest(
      auth: ComputerUseAuth,
    ): Promise<ComputerUseAuthorizationRequestCreateResponse> {
      return await run(async () => {
        const response = await accept(
          authorizationRequestsClient().create({
            headers: authenticate(auth),
            body: {},
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestCreateComputerUseAuthorizationRequest(
      auth: ComputerUseAuth,
      statuses: readonly (200 | 400 | 401 | 403 | 404 | 409)[],
    ) {
      return await run(async () => {
        return await accept(
          authorizationRequestsClient().create({
            headers: authenticate(auth),
            body: {},
          }),
          statuses,
        );
      });
    },

    async readComputerUseAuthorizationRequest(
      actor: ApiTestUser,
      requestToken: string,
    ): Promise<ComputerUseAuthorizationRequestResponse> {
      return await run(async () => {
        const response = await accept(
          authorizationRequestsClient().get({
            headers: authenticate(actor),
            params: { requestToken },
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestReadComputerUseAuthorizationRequest(
      actor: ApiTestUser | null,
      requestToken: string,
      statuses: readonly (200 | 401 | 403 | 404 | 410)[],
    ) {
      return await run(async () => {
        return await accept(
          authorizationRequestsClient().get({
            headers: authenticate(actor),
            params: { requestToken },
          }),
          statuses,
        );
      });
    },

    async applyComputerUseAuthorizationRequest(
      actor: ApiTestUser,
      requestToken: string,
      computerUseHostId: string,
    ): Promise<ComputerUseAuthorizationRequestApplyResponse> {
      return await run(async () => {
        const response = await accept(
          authorizationRequestsClient().apply({
            headers: authenticate(actor),
            params: { requestToken },
            body: { computerUseHostId },
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestApplyComputerUseAuthorizationRequest(
      actor: ApiTestUser | null,
      requestToken: string,
      computerUseHostId: string,
      statuses: readonly (200 | 401 | 403 | 404 | 410)[],
    ) {
      return await run(async () => {
        return await accept(
          authorizationRequestsClient().apply({
            headers: authenticate(actor),
            params: { requestToken },
            body: { computerUseHostId },
          }),
          statuses,
        );
      });
    },
  };
}
