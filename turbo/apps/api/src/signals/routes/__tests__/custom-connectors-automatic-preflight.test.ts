import { publishedChannelMessages } from "./helpers/realtime-publications";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { randomUUID } from "node:crypto";
import { http } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";

import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { connectorOAuthCompletionRoutes } from "../connector-oauth-completion";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { mockEnv } from "../../../lib/env";
import {
  createConnectorBddApi,
  mockAutomaticMcpOAuthProvider,
} from "./helpers/api-bdd-connectors";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);

type Registration = "cimd" | "dcr" | "none";

function uniqueHost(label = "automatic-mcp"): string {
  return `${label}-${randomUUID()}.example.test`;
}

function installProvider(
  registration: Registration,
  options: { readonly endpoint?: string; readonly resource?: string } = {},
) {
  if (registration === "cimd") {
    // CIMD client IDs must be HTTPS, so publish them from the hosted API origin.
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  }
  return mockAutomaticMcpOAuthProvider(context, {
    registration,
    authentication: registration === "none" ? "none" : "oauth",
    endpoint: options.endpoint ?? `https://${uniqueHost()}/server`,
    issuer: `https://${uniqueHost("issuer")}`,
    ...(options.resource === undefined ? {} : { resource: options.resource }),
  });
}

async function createAutomaticConnector(actor: ApiTestUser, endpoint: string) {
  return await connectors.createCustomConnector(actor, {
    kind: "mcp",
    displayName: `Automatic ${randomUUID().slice(0, 8)}`,
    endpoint,
    transport: "streamable-http",
    authMode: "automatic",
    fields: [],
    headerInjections: [],
    queryInjections: [],
  });
}

function stateOf(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  return state;
}

function consentQuery(
  provider: ReturnType<typeof installProvider>,
  authorizationUrl: string,
) {
  return {
    state: stateOf(authorizationUrl),
    code: `code-${randomUUID()}`,
    iss: provider.issuer,
  };
}

async function consent(
  provider: ReturnType<typeof installProvider>,
  authorizationUrl: string,
) {
  return await connectors.completeCustomConnectorOAuth2CallbackResult(
    consentQuery(provider, authorizationUrl),
  );
}

/** Connects through the parent resource the provider advertises. */
async function connectWithParentResource(
  registration: "cimd" | "dcr",
  resourceOf: (origin: string) => string,
) {
  const origin = `https://${uniqueHost()}`;
  const endpoint = `${origin}/tenant/mcp?profile=full`;
  const resource = resourceOf(origin);
  const provider = installProvider(registration, { endpoint, resource });
  const admin = bdd.user();
  const connector = await createAutomaticConnector(admin, endpoint);
  const authorizationUrl = await connectors.startCustomConnectorOAuth2(
    admin,
    connector.id,
  );
  const completed = await consent(provider, authorizationUrl);
  const accounts = await connectors.listCustomConnectorAccounts(
    admin,
    connector.id,
  );
  return {
    probedEndpoints: [...new Set(provider.endpointRequests)],
    authorizationResource: new URL(authorizationUrl).searchParams.get(
      "resource",
    ),
    tokenResources: provider.tokenBodies.map((body) => {
      return body.get("resource");
    }),
    callbackStatus: completed.body.status,
    accounts: accounts.map((account) => {
      return {
        connectionStatus: account.connectionStatus,
        oauthScopes: account.oauthScopes,
      };
    }),
    expected: { endpoint, resource },
  };
}

async function rejectIncompatibleResource(
  resource: (origin: string) => string,
) {
  const origin = `https://${uniqueHost()}`;
  const endpoint = `${origin}/tenant/mcp`;
  const provider = installProvider("dcr", {
    endpoint,
    resource: resource(origin),
  });
  const admin = bdd.user();
  const connector = await createAutomaticConnector(admin, endpoint);
  const started = await connectors.requestStartCustomConnectorOAuth2(
    admin,
    connector.id,
    [400],
  );
  const accounts = await connectors.listCustomConnectorAccounts(
    admin,
    connector.id,
  );
  return {
    code: "error" in started.body ? started.body.error.code : null,
    tokenRequests: provider.tokenBodies.length,
    accounts: accounts.length,
  };
}

/** Starts an add or reconnect and completes consent when the provider needs it. */
async function connectAccount(
  provider: ReturnType<typeof installProvider>,
  actor: ApiTestUser,
  connectorId: string,
  account: Parameters<typeof connectors.requestStartCustomConnectorOAuth2>[3],
  registration: Registration,
): Promise<string> {
  const started = await connectors.requestStartCustomConnectorOAuth2(
    actor,
    connectorId,
    [200],
    account,
  );
  if (!("result" in started.body)) {
    throw new Error("Expected a successful start");
  }
  if (started.body.result === "connected") {
    expect(registration).toBe("none");
    return started.body.connectionId;
  }
  expect(registration).not.toBe("none");
  const completed = await consent(provider, started.body.authorizationUrl);
  expect(completed.body.status).toBe("success");
  const accounts = await connectors.listCustomConnectorAccounts(
    actor,
    connectorId,
  );
  const [only] = accounts;
  if (!only) {
    throw new Error("Expected a connected account");
  }
  return only.id;
}

async function reconnectOnlyExactAccount(registration: Registration) {
  const provider = installProvider(registration);
  const admin = bdd.user();
  const member = bdd.user({
    orgId: admin.orgId ?? undefined,
    orgRole: "org:member",
  });
  const outsider = bdd.user();
  const connector = await createAutomaticConnector(admin, provider.endpoint);
  await connectors.shareCustomConnector(admin, connector.id);
  const otherDefinition = await createAutomaticConnector(
    admin,
    provider.endpoint,
  );
  const accountId = await connectAccount(
    provider,
    admin,
    connector.id,
    { intent: "add" },
    registration,
  );

  const mismatched = [
    { actor: member, connectorId: connector.id, connectionId: accountId },
    { actor: outsider, connectorId: connector.id, connectionId: accountId },
    { actor: admin, connectorId: otherDefinition.id, connectionId: accountId },
    { actor: admin, connectorId: connector.id, connectionId: randomUUID() },
  ];
  const codes: (string | null)[] = [];
  for (const attempt of mismatched) {
    const response = await connectors.requestStartCustomConnectorOAuth2(
      attempt.actor,
      attempt.connectorId,
      [404],
      { intent: "reconnect", connectionId: attempt.connectionId },
    );
    codes.push("error" in response.body ? response.body.error.code : null);
  }
  expect(codes).toStrictEqual([
    "NOT_FOUND",
    "NOT_FOUND",
    "NOT_FOUND",
    "NOT_FOUND",
  ]);

  const reconnectedId = await connectAccount(
    provider,
    admin,
    connector.id,
    { intent: "reconnect", connectionId: accountId },
    registration,
  );
  expect(reconnectedId).toBe(accountId);
  const notice = {
    channel: `user-org:${admin.userId}:${admin.orgId}:member`,
    payload: { customConnectorId: connector.id },
  };
  expect(
    publishedChannelMessages(context.mocks, "connector:changed"),
  ).toStrictEqual([notice, notice]);
  await expect(
    connectors.listCustomConnectorAccounts(admin, connector.id),
  ).resolves.toMatchObject([{ id: accountId, connectionStatus: "connected" }]);
  await expect(
    connectors.listCustomConnectorAccounts(member, connector.id),
  ).resolves.toStrictEqual([]);
}

describe("Automatic custom connector preflight", () => {
  it("custom-connectors-automatic-preflight-003 rejects a protected resource on another origin before granting an account", async () => {
    await expect(
      rejectIncompatibleResource(() => {
        return `https://${uniqueHost("foreign-mcp")}/`;
      }),
    ).resolves.toStrictEqual({
      code: "MCP_OAUTH_DISCOVERY_INVALID",
      tokenRequests: 0,
      accounts: 0,
    });
  });

  it("custom-connectors-automatic-preflight-006 rejects a protected resource on a different path before granting an account", async () => {
    await expect(
      rejectIncompatibleResource((origin) => {
        return `${origin}/other`;
      }),
    ).resolves.toStrictEqual({
      code: "MCP_OAUTH_DISCOVERY_INVALID",
      tokenRequests: 0,
      accounts: 0,
    });
  });

  it("custom-connectors-automatic-preflight-001 connects cimd through a parent resource and keeps the transport query", async () => {
    const result = await connectWithParentResource("cimd", (origin) => {
      return `${origin}/tenant`;
    });
    expect(result).toStrictEqual({
      probedEndpoints: [result.expected.endpoint],
      authorizationResource: result.expected.resource,
      tokenResources: [result.expected.resource],
      callbackStatus: "success",
      accounts: [
        { connectionStatus: "connected", oauthScopes: ["read", "write"] },
      ],
      expected: result.expected,
    });
  });

  it("custom-connectors-automatic-preflight-002 connects dcr through an origin resource and keeps the transport query", async () => {
    const result = await connectWithParentResource("dcr", (origin) => {
      return origin;
    });
    expect(result).toStrictEqual({
      probedEndpoints: [result.expected.endpoint],
      authorizationResource: result.expected.resource,
      tokenResources: [result.expected.resource],
      callbackStatus: "success",
      accounts: [
        { connectionStatus: "connected", oauthScopes: ["read", "write"] },
      ],
      expected: result.expected,
    });
  });

  it("custom-connectors-automatic-preflight-011 keeps the exact endpoint query through discovery and connection", async () => {
    const endpoint = `https://${uniqueHost()}/server?lang=en&tag=a&tag=b&empty=&q=hello%20world&plus=a+b`;
    const provider = installProvider("dcr", { endpoint });
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, endpoint);
    const started = await connectors.requestStartCustomConnectorOAuth2(
      admin,
      connector.id,
      [200],
    );
    if (
      !("result" in started.body) ||
      started.body.result !== "authorization"
    ) {
      throw new Error("Expected an authorization start");
    }
    const authorizationUrl = started.body.authorizationUrl;
    const completed = await consent(provider, authorizationUrl);
    expect(completed.body.status).toBe("success");
    expect([...new Set(provider.endpointRequests)]).toStrictEqual([endpoint]);
    expect(new URL(authorizationUrl).searchParams.get("resource")).toBe(
      endpoint,
    );
    expect(
      provider.tokenBodies.map((body) => {
        return body.get("resource");
      }),
    ).toStrictEqual([endpoint]);
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toHaveLength(1);
  });

  it("custom-connectors-automatic-preflight-012 reconnects a cimd account only for its exact user, org and definition", async () => {
    await expect(reconnectOnlyExactAccount("cimd")).resolves.toBeUndefined();
  });

  it("custom-connectors-automatic-preflight-013 reconnects a dcr account only for its exact user, org and definition", async () => {
    await expect(reconnectOnlyExactAccount("dcr")).resolves.toBeUndefined();
  });

  it("custom-connectors-automatic-preflight-014 reconnects a no-auth account only for its exact user, org and definition", async () => {
    await expect(reconnectOnlyExactAccount("none")).resolves.toBeUndefined();
  });

  it.each([
    ["018", "cimd"],
    ["019", "dcr"],
  ] as const)(
    "custom-connectors-automatic-preflight-%s rejects %s consent after the owner deletes the definition",
    async (_id, registration) => {
      const provider = installProvider(registration);
      const admin = bdd.user();
      const connector = await createAutomaticConnector(
        admin,
        provider.endpoint,
      );
      const authorizationUrl = await connectors.startCustomConnectorOAuth2(
        admin,
        connector.id,
      );
      await connectors.deleteCustomConnector(admin, connector.id);

      const client = setupApp({
        context,
        routes: connectorOAuthCompletionRoutes,
      })(connectorOAuthCompletionContract);
      const rejected = await accept(
        client.submitReturn({
          body: {
            target: { kind: "custom" },
            query: consentQuery(provider, authorizationUrl),
          },
        }),
        [400],
      );
      expect(rejected.body.error.message).toBe(
        "Invalid or expired connector authorization",
      );
      expect(provider.tokenBodies).toHaveLength(0);
      await expect(
        connectors.listCustomConnectors(admin),
      ).resolves.toStrictEqual([]);
    },
  );

  it("custom-connectors-automatic-preflight-021 rejects consent for a reconnect account deleted after authorization starts", async () => {
    const provider = installProvider("dcr");
    const admin = bdd.user();
    const connector = await createAutomaticConnector(admin, provider.endpoint);
    const accountId = await connectAccount(
      provider,
      admin,
      connector.id,
      { intent: "add" },
      "dcr",
    );
    const authorizationUrl = await connectors.startCustomConnectorOAuth2(
      admin,
      connector.id,
      { intent: "reconnect", connectionId: accountId },
    );
    await connectors.deleteCustomConnectorAccount(
      admin,
      connector.id,
      accountId,
    );
    const completed = await consent(provider, authorizationUrl);
    expect(completed.body.status).toBe("error");
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toStrictEqual([]);
  });
  it.each(["cimd", "dcr", "none"] as const)(
    "pf-307 stops %s discovery if the owner changes the definition before consent",
    async (registration) => {
      const admin = bdd.user();
      const previous = installProvider(registration);
      const connector = await createAutomaticConnector(
        admin,
        previous.endpoint,
      );
      const nextEndpoint = `https://${uniqueHost("changed-mcp")}/server`;
      const entered = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      onTestFinished(() => {
        if (!release.settled()) {
          release.resolve();
        }
      });
      server.use(
        http.post(previous.endpoint, async () => {
          if (!entered.settled()) {
            entered.resolve();
          }
          await release.promise;
        }),
      );

      const pending = connectors.requestStartCustomConnectorOAuth2(
        admin,
        connector.id,
        [502],
      );
      await Promise.race([
        entered.promise,
        pending.then(() => {
          throw new Error("Expected discovery to enter the previous provider");
        }),
      ])
        .then(async () => {
          await connectors.updateCustomConnector(admin, connector.id, {
            kind: "mcp",
            displayName: connector.displayName,
            endpoint: nextEndpoint,
            transport: "streamable-http",
            authMode: "automatic",
            fields: [],
            headerInjections: [],
            queryInjections: [],
          });
        })
        .finally(() => {
          release.resolve();
        });
      const stopped = await pending;
      expect(stopped.body).toMatchObject({
        error: { code: "MCP_OAUTH_PROVIDER_UNAVAILABLE" },
      });
      expect(previous.registrationBodies).toStrictEqual([]);
      expect(previous.tokenBodies).toStrictEqual([]);
      await expect(
        connectors.listCustomConnectorAccounts(admin, connector.id),
      ).resolves.toStrictEqual([]);

      const current = installProvider(registration, { endpoint: nextEndpoint });
      const connectionId = await connectAccount(
        current,
        admin,
        connector.id,
        { intent: "add" },
        registration,
      );
      expect([...new Set(current.endpointRequests)]).toStrictEqual([
        nextEndpoint,
      ]);
      await expect(
        connectors.listCustomConnectorAccounts(admin, connector.id),
      ).resolves.toMatchObject([
        { id: connectionId, connectionStatus: "connected" },
      ]);
    },
  );

  it("requires reconnecting a stored none account when an automatic MCP endpoint changes to OAuth", async () => {
    const admin = bdd.user();
    const publicProvider = installProvider("none");
    const connector = await createAutomaticConnector(
      admin,
      publicProvider.endpoint,
    );
    const connectionId = await connectAccount(
      publicProvider,
      admin,
      connector.id,
      { intent: "add" },
      "none",
    );

    const oauthProvider = installProvider("cimd");
    await connectors.updateCustomConnector(admin, connector.id, {
      kind: "mcp",
      displayName: connector.displayName,
      endpoint: oauthProvider.endpoint,
      transport: "streamable-http",
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });

    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toMatchObject([
      {
        id: connectionId,
        connectionStatus: "reconnect-required",
        reconnectReason: "configuration_invalid",
      },
    ]);

    const reconnectedId = await connectAccount(
      oauthProvider,
      admin,
      connector.id,
      { intent: "reconnect", connectionId },
      "cimd",
    );
    expect(reconnectedId).toBe(connectionId);
    await expect(
      connectors.listCustomConnectorAccounts(admin, connector.id),
    ).resolves.toMatchObject([
      {
        id: connectionId,
        authMethod: "oauth",
        connectionStatus: "connected",
        reconnectReason: null,
      },
    ]);
  });
});
