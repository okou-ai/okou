import { nodeTunnelRoutes } from "../../node-tunnel";
import {
  nodeTunnelContract,
  type IrohHostTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { randomUUID } from "node:crypto";

import {
  computerUseHostsContract,
  computerUseSessionHostsContract,
  type ComputerUseHost,
  type ComputerUseHostListResponse,
} from "@okouai/api-contracts/contracts/computer-use";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import type { ApiTestUser } from "./api-bdd";
import { createRouteMocks } from "./route-test";
import { computerUseRoutes } from "../../computer-use";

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
  readonly rendezvous?: boolean;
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
  readonly irohTransport?: IrohHostTransport | null;
  readonly headers?: Readonly<Record<string, string>>;
}

const DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES = ["node.tunnel.v2"] as const;

function hostRuntimeBody(options: ComputerUseHostStartOptions = {}) {
  return {
    // Every Desktop registers with its installation; a new one per start
    // unless the test is exercising reactivation of the same installation.
    ...(options.rendezvous ||
    options.supportedCapabilities?.includes("node.v3.presence.v1")
      ? {
          rendezvous: options.rendezvous === true,
          presenceOnly: true,
          livenessMode: "presence" as const,
        }
      : {}),
    installationId: options.installationId ?? randomUUID(),
    hostName: options.hostName ?? "BDD Desktop",
    appVersion: options.appVersion ?? "1.9.1",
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
    ...(options.irohTransport === undefined
      ? {}
      : { irohTransport: options.irohTransport }),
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

  return {
    requestTunnelPipe(auth: ComputerUseAuth, connectionId: string) {
      return run(() => {
        return accept(
          setupApp({ context, routes: nodeTunnelRoutes })(
            nodeTunnelContract,
          ).createPipe({ headers: authenticate(auth), body: { connectionId } }),
          [403],
        );
      });
    },

    v3Access(connection: ComputerUseTestConnection) {
      return run(() => {
        return accept(
          sessionHostsClient().v3Access(hostRequest(connection)),
          [200],
        );
      });
    },
    v3Pair(connection: ComputerUseTestConnection, ticketId: string) {
      const request = hostRequest(connection);
      return run(() => {
        return accept(
          sessionHostsClient().v3Pair({
            ...request,
            body: { ...request.body, ticketId },
          }),
          [200, 409],
        );
      });
    },
    rendezvous(connection: ComputerUseTestConnection) {
      return run(() => {
        return accept(
          sessionHostsClient().rendezvous(hostRequest(connection)),
          [200],
        );
      });
    },
    async registerComputerUseHostRejected(
      actor: ApiTestUser,
      options: ComputerUseHostStartOptions = {},
    ) {
      return await run(async () => {
        return await accept(
          sessionHostsClient().register({
            headers: authenticateHost(actor),
            body: hostRuntimeBody(options),
          }),
          [403],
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
            ...(options.headers ? { extraHeaders: options.headers } : {}),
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

    async requestReadComputerUseHost<S extends 200 | 401 | 403 | 404 | 503>(
      actor: ComputerUseAuth,
      hostId: string,
      statuses: readonly S[],
    ) {
      return await run(async () => {
        return await accept(
          hostsClient().get({
            headers: authenticate(actor),
            params: { hostId },
          }),
          statuses,
        );
      });
    },

    async readComputerUseHost(
      actor: ComputerUseAuth,
      hostId: string,
    ): Promise<ComputerUseHost> {
      return await run(async () => {
        const response = await accept(
          hostsClient().get({
            headers: authenticate(actor),
            params: { hostId },
          }),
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
      readonly irohRelays?: readonly string[];
      readonly irohRelayToken?: string;
    }> {
      return await run(async () => {
        const baseRequest = hostRequest(connection);
        const response = await accept(
          sessionHostsClient().heartbeat({
            ...baseRequest,
            ...(options.headers ? { extraHeaders: options.headers } : {}),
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
  };
}
