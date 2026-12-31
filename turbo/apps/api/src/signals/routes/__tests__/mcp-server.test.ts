import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { mcpServerContract } from "@okouai/api-contracts/contracts/mcp-server";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { createAppWithRoutes } from "../../../app-factory-core";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { mcpServerRoutes } from "../mcp-server";
import { orgReadRoutes } from "../org-read";
import {
  deleteOrgMembership$,
  seedOrgMembership$,
} from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import { createMcpWebApi } from "./helpers/mcp-web-api";

const context = testContext();
const store = createStore();
const client = setupApp({ context, routes: mcpServerRoutes })(
  mcpServerContract,
);

const ISSUER = "https://clerk.mcp.example.test";
const RESOURCE = "https://api.mcp.example.test/mcp";
const METADATA_URL =
  "https://api.mcp.example.test/.well-known/oauth-protected-resource/mcp";
const DEFAULT_SCOPES =
  "openid email profile user:org:read okou:chat:read okou:project:read okou:subscription:read okou:chat:send okou:chat:manage okou:run:cancel okou:remote:read okou:remote:connect okou:connector:read okou:connector:request offline_access";
const FULL_GRANT =
  "user:org:read okou:chat:read okou:project:read okou:subscription:read okou:chat:send okou:chat:manage okou:run:cancel";
const LEGACY_VERSION = "2025-11-25";

const issuerKeys = generateKeyPairSync("rsa", { modulusLength: 2048 });
const issuerKeyId = randomUUID();

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

/** Configures the MCP resource and publishes the issuer's signing key. */
function configureMcp(): void {
  mockEnv(
    "CLERK_PUBLISHABLE_KEY",
    "pk_test_" + Buffer.from("clerk.mcp.example.test$").toString("base64url"),
  );
  mockEnv("MCP_RESOURCE_URL", RESOURCE);
  mockEnv("MCP_OAUTH_ISSUER", ISSUER);
  server.use(
    http.get("https://api.clerk.com/v1/jwks", () => {
      return HttpResponse.json({
        keys: [
          {
            ...issuerKeys.publicKey.export({ format: "jwk" }),
            kid: issuerKeyId,
            alg: "RS256",
            use: "sig",
          },
        ],
      });
    }),
  );
}

/**
 * A signed-in member of a fresh workspace on the configured MCP resource; the
 * token checks read the membership seeded here.
 */
async function member(): Promise<Member> {
  configureMcp();
  const identity = {
    userId: `user_${randomUUID().replaceAll("-", "").slice(0, 27)}`,
    orgId: `org_${randomUUID()}`,
  };
  await store.set(
    seedOrgMembership$,
    { ...identity, role: "member" },
    context.signal,
  );
  createRouteMocks(context).clerk.session(
    identity.userId,
    identity.orgId,
    "org:member",
  );
  return identity;
}

function encode(value: Record<string, unknown>): string {
  return Buffer.from(JSON.stringify(value)).toString("base64url");
}

function accessToken(
  identity: Member,
  options: {
    readonly claims?: Record<string, unknown>;
    readonly type?: string;
  } = {},
): string {
  const seconds = Math.floor(now() / 1000);
  const input = `${encode({
    alg: "RS256",
    kid: issuerKeyId,
    typ: options.type ?? "at+jwt",
  })}.${encode({
    iss: ISSUER,
    aud: RESOURCE,
    sub: identity.userId,
    org_id: identity.orgId,
    client_id: "mcp_test_client",
    scope: FULL_GRANT,
    iat: seconds,
    nbf: seconds - 1,
    exp: seconds + 3600,
    ...options.claims,
  })}`;
  const signature = sign(
    "RSA-SHA256",
    Buffer.from(input),
    issuerKeys.privateKey,
  ).toString("base64url");
  return `${input}.${signature}`;
}

function legacyHeaders(token?: string) {
  return {
    ...(token ? { authorization: `Bearer ${token}` } : {}),
    accept: "application/json, text/event-stream",
    "MCP-Protocol-Version": LEGACY_VERSION,
  };
}

async function listTools(token?: string) {
  return await client.request({
    extraHeaders: legacyHeaders(token),
    body: { jsonrpc: "2.0", id: 1, method: "tools/list", params: {} },
  });
}

/** Calls tools/list and reports the status with its body. */
async function listToolsOutcome(token: string) {
  const response = await accept(listTools(token), [200, 401, 403]);
  return { status: response.status, body: response.body };
}

const invalidToken = Object.freeze({
  status: 401,
  body: { error: "invalid_token" },
});

describe("external MCP authentication and transport", () => {
  it("mcp-server-002 rejects a token issued for another resource", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(
        accessToken(identity, {
          claims: { aud: "https://different-resource.example.test/mcp" },
        }),
      ),
    ).resolves.toStrictEqual(invalidToken);
  });

  it("accepts an OAuth token without an aud claim", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(accessToken(identity, { claims: { aud: undefined } })),
    ).resolves.toMatchObject({ status: 200 });
  });

  it("mcp-server-001 advertises native-client scopes without adding them to the default consent", async () => {
    configureMcp();

    const [metadata, unauthenticated] = await Promise.all([
      accept(client.metadata(), [200]),
      accept(listTools(), [401]),
    ]);

    expect(metadata.body).toMatchObject({
      resource: RESOURCE,
      authorization_servers: [ISSUER],
      scopes_supported: DEFAULT_SCOPES.split(" "),
    });
    expect(unauthenticated.headers.get("www-authenticate")).toBe(
      `Bearer resource_metadata="${METADATA_URL}", scope="${DEFAULT_SCOPES}"`,
    );
  });

  it("mcp-server-007 rejects a token whose subject is not a user", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(
        accessToken(identity, { claims: { sub: "machine_client" } }),
      ),
    ).resolves.toStrictEqual(invalidToken);
  });

  it("mcp-server-008 rejects an expired token", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(accessToken(identity, { claims: { exp: 1 } })),
    ).resolves.toStrictEqual(invalidToken);
  });

  it("mcp-server-010 rejects a signed token with the generic JWT type", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(accessToken(identity, { type: "JWT" })),
    ).resolves.toStrictEqual(invalidToken);
  });

  it("mcp-server-012 rejects a token with a tampered signature", async () => {
    const identity = await member();
    const [header, payload] = accessToken(identity).split(".");
    const zeroSignature = Buffer.alloc(256).toString("base64url");

    const response = await accept(
      listTools(`${header}.${payload}.${zeroSignature}`),
      [401],
    );

    expect(response.body).toStrictEqual({ error: "invalid_token" });
    expect(response.headers.get("www-authenticate")).toBe(
      `Bearer resource_metadata="${METADATA_URL}", scope="${DEFAULT_SCOPES}", error="invalid_token"`,
    );
  });

  it("mcp-server-015 rejects a token for an organization the user does not belong to", async () => {
    const identity = await member();

    await expect(
      listToolsOutcome(
        accessToken(identity, { claims: { org_id: `org_${randomUUID()}` } }),
      ),
    ).resolves.toStrictEqual(invalidToken);
  });

  it("mcp-server-017 rejects a removed member once the membership cache expires", async () => {
    const identity = await member();
    const token = accessToken(identity);
    await expect(listToolsOutcome(token)).resolves.toMatchObject({
      status: 200,
    });

    await store.set(deleteOrgMembership$, identity, context.signal);
    mockNow(now() + 61_000);

    await expect(listToolsOutcome(token)).resolves.toStrictEqual(invalidToken);
  });

  it("mcp-server-020 acknowledges a legacy initialization notification without caching", async () => {
    const identity = await member();

    const response = await accept(
      client.request({
        extraHeaders: legacyHeaders(accessToken(identity)),
        body: { jsonrpc: "2.0", method: "notifications/initialized" },
      }),
      [202],
    );

    expect(response.headers.get("cache-control")).toBe("no-store");
  });

  it("mcp-server-022 rejects standalone stateless GET and DELETE sessions", async () => {
    const identity = await member();
    const headers = legacyHeaders(accessToken(identity));

    const responses = await Promise.all([
      accept(client.get({ extraHeaders: headers }), [405]),
      accept(client.delete({ extraHeaders: headers }), [405]),
    ]);

    expect(
      responses.map((response: { readonly status: number }) => {
        return response.status;
      }),
    ).toStrictEqual([405, 405]);
  });

  it("keeps a cursor error separate from two initial lists in one legacy SSE batch", async () => {
    const identity = await member();
    const call = (id: string, args: Record<string, number>) => {
      return {
        jsonrpc: "2.0",
        id,
        method: "tools/call",
        params: { name: "get_chat_thread_list", arguments: args },
      };
    };
    const response = await accept(
      client.request({
        extraHeaders: legacyHeaders(accessToken(identity)),
        body: [
          call("first 🌏", {}),
          call("next", { sinceSeqId: 1 }),
          call("second", {}),
        ],
      }),
      [200],
    );
    expect(response.headers.get("content-type")).toContain("text/event-stream");
    if (typeof response.body !== "string") {
      throw new Error("Expected a legacy event stream");
    }
    const messages = response.body.split("\n").flatMap((line): unknown[] => {
      return line.startsWith("data: ") ? [JSON.parse(line.slice(6))] : [];
    });
    expect(messages).toHaveLength(3);
    expect(messages).toContainEqual(
      expect.objectContaining({
        id: "next",
        result: expect.objectContaining({ isError: true }),
      }),
    );
    const structuredContent = {
      snapshot: { chatThreads: [], latestEventId: null, latestSeqId: null },
      events: [],
      hasMore: false,
    };
    for (const id of ["first 🌏", "second"]) {
      expect(messages).toContainEqual(
        expect.objectContaining({
          id,
          result: expect.objectContaining({
            structuredContent,
            content: [
              { type: "text", text: JSON.stringify(structuredContent) },
            ],
          }),
        }),
      );
    }
  });

  it("mcp-server-028 serves the next request after an SSE consumer cancels", async () => {
    const identity = await member();
    const token = accessToken(identity);

    // The shared request helpers buffer whole bodies, so consume the real
    // application response directly to cancel its stream mid-flight.
    const streamed = await createAppWithRoutes({
      signal: context.signal,
      routes: mcpServerRoutes,
    }).request("/mcp", {
      method: "POST",
      headers: {
        ...legacyHeaders(token),
        "content-type": "application/json",
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 1,
        method: "tools/call",
        params: { name: "get_chat_thread_list", arguments: {} },
      }),
    });
    expect(streamed.status).toBe(200);
    expect(streamed.headers.get("content-type")).toContain("text/event-stream");
    await streamed.body?.cancel();

    await expect(listToolsOutcome(token)).resolves.toMatchObject({
      status: 200,
    });
  });

  it("pf-096 rejects Origin null before authorization", async () => {
    configureMcp();
    const app = createAppWithRoutes({
      signal: context.signal,
      routes: mcpServerRoutes,
    });
    const response = await app.request("/mcp", {
      method: "POST",
      headers: {
        origin: "null",
        "content-type": "application/json",
        ...legacyHeaders(),
      },
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 1,
        method: "tools/list",
        params: {},
      }),
    });

    expect(response.status).toBe(403);
    await expect(response.json()).resolves.toStrictEqual({
      error: "Forbidden Origin",
    });
  });

  it("pf-099 allows bearer MCP discovery from third-party HTTPS origin and rejects cookies", async () => {
    const identity = await member();
    const token = accessToken(identity);
    const app = createAppWithRoutes({
      signal: context.signal,
      routes: mcpServerRoutes,
    });
    const body = JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method: "tools/list",
      params: {},
    });

    const [allowed, withCookie] = await Promise.all([
      app.request("/mcp", {
        method: "POST",
        headers: {
          origin: "https://client.example.test",
          "content-type": "application/json",
          ...legacyHeaders(token),
        },
        body,
      }),
      app.request("/mcp", {
        method: "POST",
        headers: {
          origin: "https://client.example.test",
          cookie: "session=forbidden",
          "content-type": "application/json",
          ...legacyHeaders(token),
        },
        body,
      }),
    ]);

    expect(allowed.status).toBe(200);
    expect(allowed.headers.get("access-control-allow-origin")).toBe("*");
    expect(withCookie.status).toBe(403);
    await expect(withCookie.json()).resolves.toStrictEqual({
      error: "Forbidden Origin",
    });
  });
});

function enableClerkMcp() {
  mockEnv("MCP_CLERK_ENABLED", "true");
  const reports: unknown[] = [];
  server.use(
    http.post("https://api.clerk.com/v1/mcp_events", async ({ request }) => {
      reports.push(await request.json());
      return new HttpResponse(null, { status: 204 });
    }),
  );
  return reports;
}

function postHogEvents(status = 200) {
  mockEnv("ENV", "production");
  mockEnv("POSTHOG_KEY", "test-project");
  mockEnv("POSTHOG_HOST", "https://analytics.example.test");
  const events: unknown[] = [];
  server.use(
    http.post(
      "https://analytics.example.test/capture/",
      async ({ request }) => {
        events.push(await request.json());
        return new HttpResponse(null, { status });
      },
    ),
  );
  return events;
}

async function returnFromSignup(mcpSignupClientId: string, createdAt = now()) {
  context.mocks.clerk.users.getUser.mockImplementation((id: unknown) => {
    return Promise.resolve({ id: String(id), createdAt });
  });
  const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
  await accept(
    org.verifyConsent({
      headers: { authorization: "Bearer clerk-session" },
      body: { mcpSignupClientId },
    }),
    [200],
  );
}

describe("MCP first authorization attribution", () => {
  it("counts a matching signup only once, after authorization and before any chat", async () => {
    enableClerkMcp();
    const identity = await member();
    const events = postHogEvents();
    const clientId = "https://chatgpt.com/oauth/codex/XuuuHAzzHOni/client.json";
    await returnFromSignup(clientId);
    await accept(listTools(), [401]);
    await accept(
      listTools(
        accessToken(identity, {
          claims: { client_id: clientId, org_id: `org_${randomUUID()}` },
        }),
      ),
      [403],
    );
    expect(events).toHaveLength(0);

    const token = accessToken(identity, { claims: { client_id: clientId } });
    await accept(
      client.request({
        extraHeaders: legacyHeaders(token),
        body: {
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {
            protocolVersion: LEGACY_VERSION,
            capabilities: {},
            clientInfo: { name: "untrusted", version: "1" },
          },
        },
      }),
      [200],
    );
    expect(events).toMatchObject([
      {
        event: "mcp_first_authorized",
        distinct_id: identity.userId,
        properties: {
          client: "Codex",
          is_new_user: true,
          client_id_hash: expect.stringMatching(/^[a-f0-9]{64}$/u),
          $set_once: { first_mcp_client: "Codex", mcp_signup_client: "Codex" },
        },
      },
    ]);
    expect(JSON.stringify(events)).not.toContain(clientId);
    expect(JSON.stringify(events)).not.toContain(token);
    await accept(listTools(token), [200]);
    const other = { userId: identity.userId, orgId: `org_${randomUUID()}` };
    await store.set(seedOrgMembership$, other, context.signal);
    await accept(
      listTools(
        accessToken(other, {
          claims: {
            client_id: "https://claude.ai/oauth/claude-code-client-metadata",
          },
        }),
      ),
      [200],
    );
    expect(events).toHaveLength(1);
  });

  it("does not credit a different client for a signup, even across concurrent first requests", async () => {
    const identity = await member();
    const events = postHogEvents();
    await returnFromSignup("https://chatgpt.com/oauth/codex/client.json");
    const token = accessToken(identity, {
      claims: {
        client_id: "https://claude.ai/oauth/claude-code-client-metadata",
      },
    });
    await Promise.all([
      accept(listTools(token), [200]),
      accept(listTools(token), [200]),
    ]);
    expect(events).toMatchObject([
      {
        distinct_id: identity.userId,
        properties: { client: "Claude Code", is_new_user: false },
      },
    ]);
    expect(JSON.stringify(events)).not.toContain("mcp_signup_client");
  });

  it("ignores a registration link reopened by an existing account", async () => {
    const identity = await member();
    const events = postHogEvents();
    const clientId = "https://claude.ai/oauth/mcp-oauth-client-metadata";
    await returnFromSignup(clientId, now() - 86_400_000);
    await accept(
      listTools(accessToken(identity, { claims: { client_id: clientId } })),
      [200],
    );
    expect(events).toMatchObject([
      { properties: { client: "Claude", is_new_user: false } },
    ]);
  });

  it("keeps a dynamic registration's custom name out of PostHog", async () => {
    const identity = await member();
    const events = postHogEvents();
    server.use(
      http.get("https://api.clerk.com/v1/oauth_applications", () => {
        return HttpResponse.json({
          data: [
            { client_id: "mcp_test_client", name: "Private customer app" },
          ],
        });
      }),
    );
    await accept(listTools(accessToken(identity)), [200]);
    expect(events).toMatchObject([
      { properties: { client: "Other", is_new_user: false } },
    ]);
    expect(JSON.stringify(events)).not.toContain("Private customer app");
    expect(JSON.stringify(events)).not.toContain("mcp_test_client");
  });

  it.each([
    ["Clerk cannot answer", 503],
    ["only a different client matches", 200],
  ] as const)("records an unresolved client when %s", async (_, status) => {
    enableClerkMcp();
    const identity = await member();
    const events = postHogEvents();
    await returnFromSignup("mcp_test_client");
    server.use(
      http.get("https://api.clerk.com/v1/oauth_applications", () => {
        return status === 503
          ? new HttpResponse(null, { status })
          : HttpResponse.json({
              data: [{ client_id: "different_client", name: "Cursor" }],
            });
      }),
    );
    await accept(listTools(accessToken(identity)), [200]);
    expect(events).toMatchObject([
      { properties: { client: "Unresolved", is_new_user: true } },
    ]);
  });

  it("uses an exact dynamic client match for a returning user and preserves MCP on a capture failure", async () => {
    enableClerkMcp();
    const identity = await member();
    const events = postHogEvents(503);
    server.use(
      http.get("https://api.clerk.com/v1/oauth_applications", ({ request }) => {
        const clientId = new URL(request.url).searchParams.get("name_query");
        return HttpResponse.json({
          data: [
            { client_id: "other", name: "Codex" },
            { client_id: clientId, name: "Cursor" },
          ],
        });
      }),
    );
    await accept(listTools(accessToken(identity)), [200]);
    expect(events).toMatchObject([
      {
        distinct_id: identity.userId,
        properties: { client: "Cursor", is_new_user: false },
      },
    ]);
  });
});

describe("MCP browser navigation", () => {
  const navigation = {
    "sec-fetch-dest": "document",
    accept: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
  };

  it.each(["true", "false"] as const)(
    "redirects a document GET to the locale-neutral setup page (Clerk=%s)",
    async (enabled) => {
      mockEnv("MCP_CLERK_ENABLED", enabled);
      configureMcp();
      const response = await accept(
        client.get({ extraHeaders: navigation }),
        [302],
      );
      expect(response.headers.get("location")).toBe("https://www.okou.ai/mcp");
      expect(response.headers.get("cache-control")).toBe("no-store");
    },
  );

  it("keeps campaign attribution on the short link without forwarding arbitrary parameters", async () => {
    const request = setupRawAppRequest({ context, routes: mcpServerRoutes });
    const response = await request(
      "https://okou.ai/mcp?utm_source=x&utm_campaign=okou_dev&code=private&next=https://example.org",
      { headers: navigation },
    );
    expect(response.status).toBe(302);
    expect(response.headers.get("location")).toBe(
      "https://www.okou.ai/mcp?utm_source=x&utm_campaign=okou_dev",
    );
  });

  it.each([
    { accept: "text/html" },
    { accept: "text/event-stream" },
    { ...navigation, accept: "text/html;q=0, */*" },
    { ...navigation, accept: "text/html, text/event-stream" },
    { ...navigation, "mcp-protocol-version": LEGACY_VERSION },
    { ...navigation, "mcp-session-id": "session" },
    { ...navigation, "last-event-id": "resume" },
    { ...navigation, authorization: "Bearer invalid" },
  ])(
    "preserves the OAuth challenge for client GETs with %j",
    async (extraHeaders) => {
      enableClerkMcp();
      configureMcp();
      const response = await accept(client.get({ extraHeaders }), [401]);
      expect(response.headers.get("www-authenticate")).toContain(
        `resource_metadata="${METADATA_URL}"`,
      );
    },
  );

  it("keeps POST and DELETE behind OAuth even with document headers", async () => {
    enableClerkMcp();
    configureMcp();
    const post = await accept(
      client.request({ extraHeaders: navigation, body: {} }),
      [401],
    );
    const remove = await accept(
      client.delete({ extraHeaders: navigation }),
      [401],
    );
    for (const response of [post, remove]) {
      expect(response.headers.get("www-authenticate")).toContain(
        `resource_metadata="${METADATA_URL}"`,
      );
    }
  });
});

describe.each(["true", "false"] as const)(
  "MCP resource routing (Clerk=%s)",
  (enabled) => {
    const api = "https://api.okou.ai";
    const apex = "https://okou.ai";
    const tools = { jsonrpc: "2.0", id: 1, method: "tools/list", params: {} };
    function endpoint(baseUrl: string) {
      return setupApp({ context, routes: mcpServerRoutes, baseUrl })(
        mcpServerContract,
      );
    }
    beforeEach(() => {
      if (enabled === "true") {
        enableClerkMcp();
      } else {
        mockEnv("MCP_CLERK_ENABLED", "false");
      }
    });

    it.each([apex, api])(
      "binds discovery, challenges and grants to %s",
      async (origin) => {
        const identity = await member();
        mockEnv("MCP_RESOURCE_URL", api + "/mcp");
        const mcp = endpoint(origin);
        const metadata = await accept(mcp.metadata(), [200]);
        expect(metadata.body).toMatchObject({
          resource: origin + "/mcp",
          authorization_servers: [ISSUER],
        });
        const list = (token?: string) => {
          return mcp.request({
            body: tools,
            extraHeaders: legacyHeaders(token),
          });
        };
        const challenge = await accept(list(), [401]);
        expect(challenge.headers.get("www-authenticate")).toContain(
          `resource_metadata="${origin}/.well-known/oauth-protected-resource/mcp"`,
        );
        const other = origin === apex ? api : apex;
        const token = (host: string) => {
          return accessToken(identity, { claims: { aud: host + "/mcp" } });
        };
        await accept(list(token(other)), [401]);
        await accept(list(token(origin)), [200]);
      },
    );

    it("requires a grant exclusively for the new origin even during legacy rollback", async () => {
      const identity = await member();
      mockEnv("MCP_RESOURCE_URL", api + "/mcp");
      for (const aud of [undefined, [apex + "/mcp", api + "/mcp"]]) {
        const token = accessToken(identity, { claims: { aud } });
        const response = await endpoint(apex).request({
          body: tools,
          extraHeaders: legacyHeaders(token),
        });
        expect([401, 403]).toContain(response.status);
      }
    });

    it("keeps device login on the API host for a grant issued to the short link", async () => {
      const identity = await member();
      mockEnv("MCP_RESOURCE_URL", api + "/mcp");
      const token = accessToken(identity, {
        claims: {
          aud: apex + "/mcp",
          scope: "user:org:read okou:remote:read okou:remote:connect",
        },
      });
      const result = await createMcpWebApi(context, apex).call(
        token,
        "remote_enroll",
      );
      expect(result.structuredContent).toMatchObject({
        status: "prepare",
        login: expect.stringContaining("login --api-url 'https://api.okou.ai'"),
      });
    });

    it("rejects an unlisted origin instead of trusting a forwarded host", async () => {
      configureMcp();
      mockEnv("MCP_RESOURCE_URL", api + "/mcp");
      const mcp = endpoint("https://unlisted.example.org");
      const extraHeaders = { "x-forwarded-host": "okou.ai" };
      const discovery = await mcp.metadata({ extraHeaders });
      const request = await mcp.request({ body: tools, extraHeaders });
      expect([discovery.status, request.status]).toStrictEqual([421, 421]);
    });
  },
);

describe("Clerk MCP migration", () => {
  it("prepares login on the configured host API without installing before approval", async () => {
    enableClerkMcp();
    const token = accessToken(await member(), {
      claims: { scope: "user:org:read okou:remote:read okou:remote:connect" },
    });
    const result = await createMcpWebApi(context).call(token, "remote_enroll");
    expect(result.structuredContent).toMatchObject({
      status: "prepare",
      inspect: expect.stringContaining("--install-only"),
      login: expect.stringContaining(
        `login --api-url '${new URL(RESOURCE).origin}'`,
      ),
    });
    expect(result.structuredContent).not.toHaveProperty("install");
  });

  it("discovers and calls the scoped device tools through Clerk without a standalone session", async () => {
    enableClerkMcp();
    const token = accessToken(await member(), {
      claims: { scope: "user:org:read okou:remote:read okou:connector:read" },
    });
    const mcp = createMcpWebApi(context);
    await expect(mcp.rpc(token, "tools/list")).resolves.toMatchObject({
      result: {
        tools: [
          { name: "remote_setup" },
          { name: "remote_list" },
          { name: "connector_search" },
        ],
      },
    });
    const result = await mcp.call(token, "remote_list");
    expect(result.structuredContent).toStrictEqual({ devices: [] });
  });

  it("serves protected discovery and keeps tools private without challenging for offline_access", async () => {
    enableClerkMcp();
    configureMcp();
    const metadata = await accept(client.metadata(), [200]);
    expect(metadata.body).toMatchObject({
      resource: RESOURCE,
      authorization_servers: [ISSUER],
      scopes_supported: DEFAULT_SCOPES.split(" "),
    });
    const response = await accept(listTools(), [401]);
    const challenge = response.headers.get("www-authenticate");
    expect(challenge).toContain(`resource_metadata="${METADATA_URL}"`);
    expect(challenge).toContain("okou:chat:read");
    expect(challenge).not.toContain("offline_access");
    expect(response.headers.get("cache-control")).toBe("no-store");
  });

  it("never falls back to the old verifier for a missing or wrong audience and rolls back independently", async () => {
    enableClerkMcp();
    const identity = await member();
    const legacy = accessToken(identity, { claims: { aud: undefined } });
    const denied = await accept(listTools(legacy), [401]);
    expect(denied.headers.get("www-authenticate")).toContain(
      'error="invalid_token"',
    );
    await accept(
      listTools(
        accessToken(identity, { claims: { aud: "https://debug.okou.ai/mcp" } }),
      ),
      [401],
    );
    await accept(listTools(accessToken(identity, { type: "JWT" })), [401]);
    const [header, payload] = accessToken(identity).split(".");
    const invalidSignature = Buffer.alloc(256).toString("base64url");
    await accept(listTools(`${header}.${payload}.${invalidSignature}`), [401]);
    await accept(
      listTools(accessToken(identity, { claims: { exp: 1 } })),
      [401],
    );
    mockEnv("MCP_CLERK_ENABLED", "false");
    await accept(listTools(legacy), [200]);
  });

  it("checks the signed organization and continues to enforce membership and tool scopes", async () => {
    enableClerkMcp();
    const identity = await member();
    const token = accessToken(identity, {
      claims: { scope: "okou:chat:read" },
    });
    const tools = await accept(listTools(token), [200]);
    expect(JSON.stringify(tools.body)).toContain("get_chat_thread_list");
    expect(JSON.stringify(tools.body)).not.toContain("send_chat_message");
    expect(JSON.stringify(tools.body)).not.toContain("clerk_feedback");
    await accept(
      listTools(accessToken(identity, { claims: { org_id: undefined } })),
      [403],
    );
    await accept(
      listTools(
        accessToken(identity, { claims: { org_id: `org_${randomUUID()}` } }),
      ),
      [403],
    );
    await accept(
      listTools(
        accessToken(identity, {
          claims: { iss: "https://other.example.test" },
        }),
      ),
      [401, 403],
    );
    await store.set(deleteOrgMembership$, identity, context.signal);
    mockNow(now() + 61_000);
    await accept(listTools(token), [403]);
  });

  it("attributes an actual scoped tool call to its Clerk user and OAuth client without sending the bearer or result", async () => {
    const reports = enableClerkMcp();
    const identity = await member();
    const token = accessToken(identity, {
      claims: { scope: "okou:chat:read" },
    });
    const pending: Promise<unknown>[] = [];
    const app = createAppWithRoutes({
      signal: context.signal,
      routes: mcpServerRoutes,
    });
    const response = await app.request(
      "/mcp",
      {
        method: "POST",
        headers: {
          ...legacyHeaders(token),
          "content-type": "application/json",
        },
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 1,
          method: "tools/call",
          params: { name: "get_chat_thread_list", arguments: {} },
        }),
      },
      {},
      {
        props: {},
        waitUntil(task) {
          pending.push(task);
        },
        passThroughOnException() {
          throw new Error("unexpected pass-through");
        },
      },
    );
    expect(response.status).toBe(200);
    await expect(response.text()).resolves.toContain("chatThreads");
    await Promise.all(pending);
    expect(reports).toContainEqual(
      expect.objectContaining({
        events: expect.arrayContaining([
          expect.objectContaining({
            type: "tool_call",
            tool_name: "get_chat_thread_list",
            status: "success",
            user_id: identity.userId,
            client_id: "mcp_test_client",
          }),
        ]),
      }),
    );
    expect(JSON.stringify(reports)).not.toContain(token);
    expect(JSON.stringify(reports)).not.toContain("chatThreads");
    expect(JSON.stringify(reports)).not.toContain("arguments");
  });
});
