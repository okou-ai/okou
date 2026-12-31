import { makeIrohTransport } from "./iroh-host";
import { nodeTunnelRoutes } from "../../node-tunnel";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import type { ServerInferRequest } from "@okouai/api-contracts/contracts/trpc-contract";
import { randomUUID } from "node:crypto";

import {
  computerUseHostsContract,
  computerUseSessionHostsContract,
  deviceNodeContract,
  type ComputerUseHost,
  type ComputerUseHostListResponse,
  type ComputerUseHostKind,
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
  readonly endpointId: string;
}

interface ComputerUseHostStartOptions {
  readonly permissions?: {
    readonly accessibility: boolean;
    readonly screenRecording: boolean;
  };
  readonly installationId?: string;
  readonly hostKind?: ComputerUseHostKind;
  readonly hostName?: string;
  readonly appVersion?: string;
  readonly osVersion?: string;
  readonly hasLocalAgentSession?: boolean;
  readonly supportedCapabilities?: readonly string[];
  readonly irohTransport?: ServerInferRequest<
    typeof deviceNodeContract.register
  >["body"]["irohTransport"];
  readonly headers?: Readonly<Record<string, string>>;
}

const DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES = [
  "node.tunnel.v3",
  "node.v3.presence.v1",
  "node.service.v1",
] as const;

function hostRuntimeBody(
  options: ComputerUseHostStartOptions = {},
  register = false,
) {
  const installationId = options.installationId ?? randomUUID();
  return {
    // Every Desktop registers with its installation; a new one per start
    // unless the test is exercising reactivation of the same installation.
    installationId,
    ...(options.hostKind === undefined ? {} : { hostKind: options.hostKind }),
    hostName: options.hostName ?? "BDD Desktop",
    appVersion: options.appVersion ?? "1.9.1",
    osVersion: options.osVersion ?? "macOS 15",
    hasLocalAgentSession: options.hasLocalAgentSession,
    supportedCapabilities: [
      ...(options.supportedCapabilities ??
        DEFAULT_SUPPORTED_COMPUTER_USE_CAPABILITIES),
    ],
    permissions: options.permissions ?? {
      accessibility: true,
      screenRecording: true,
    },
    ...(options.irohTransport === undefined
      ? register
        ? { irohTransport: makeIrohTransport(installationId).transport }
        : {}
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
      body: {
        hostId: connection?.hostId ?? randomUUID(),
        endpointId: connection?.endpointId ?? "0".repeat(64),
      },
    };
  }

  function hostsClient(signal?: AbortSignal) {
    return setupApp({ context, routes: computerUseRoutes, signal })(
      computerUseHostsContract,
    );
  }

  function deviceClient(signal?: AbortSignal) {
    return setupApp({ context, routes: nodeTunnelRoutes, signal })(
      deviceNodeContract,
    );
  }

  return {
    requestTunnel(auth: ComputerUseAuth, connectionId: string) {
      return run(() => {
        return accept(
          setupApp({ context, routes: nodeTunnelRoutes })(
            nodeTunnelContract,
          ).connectV3({
            headers: authenticate(auth),
            query: { service: "control" },
            body: { connectionId, services: ["svc:fs"] },
          }),
          [403],
        );
      });
    },

    v3Access(connection: ComputerUseTestConnection) {
      return run(() => {
        return accept(
          setupApp({ context, routes: computerUseRoutes })(
            computerUseSessionHostsContract,
          ).v3Access({
            headers: authenticateHost(connection.actor),
            params: { hostId: connection.hostId },
            body: { endpointId: connection.endpointId },
          }),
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
          deviceClient().register({
            headers: authenticateHost(actor),
            body: hostRuntimeBody(options, true),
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
          deviceClient().register({
            headers: authenticateHost(actor),
            ...(options.headers ? { extraHeaders: options.headers } : {}),
            body: hostRuntimeBody(options, true),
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
          deviceClient(signal).register({
            headers: authenticateHost(actor),
            body: hostRuntimeBody(options, true),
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

    async syncComputerUseHostState(
      connection: ComputerUseTestConnection,
      options: ComputerUseHostStartOptions = {},
    ): Promise<{
      readonly ok: true;
      readonly hostId: string;
      readonly irohRelays?: readonly string[];
      readonly irohRelayToken?: string;
    }> {
      return await run(async () => {
        const baseRequest = hostRequest(connection);
        const response = await accept(
          deviceClient().state({
            headers: baseRequest.headers,
            ...(options.headers ? { extraHeaders: options.headers } : {}),
            body: {
              ...hostRuntimeBody(options),
              ...baseRequest.body,
            },
          }),
          [200],
        );
        return response.body;
      });
    },

    async requestComputerUseHostState(
      connection: ComputerUseTestConnection | null,
      statuses: readonly (200 | 401 | 409)[],
    ) {
      return await run(async () => {
        const { headers, body } = hostRequest(connection);
        return await accept(
          deviceClient().state({
            headers,
            body: { ...hostRuntimeBody(), ...body },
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
          deviceClient().unregister(hostRequest(connection)),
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
          deviceClient().unregister(hostRequest(connection)),
          statuses,
        );
      });
    },
  };
}
