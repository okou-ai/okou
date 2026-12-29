import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { mcpServerContract } from "@okouai/api-contracts/contracts/mcp-server";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { createAppWithRoutes } from "../../../app-factory-core";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { mcpServerRoutes } from "../mcp-server";
import {
  deleteOrgMembership$,
  seedOrgMembership$,
} from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import {
  configureMcpEnvironment,
  createMcpWebApi,
  MCP_ISSUER,
  MCP_RESOURCE,
} from "./helpers/mcp-web-api";

const context = testContext();
const store = createStore();
const client = setupApp({ context, routes: mcpServerRoutes })(
  mcpServerContract,
);

const METADATA_URL =
  "https://api.mcp.example.test/.well-known/oauth-protected-resource/mcp";
const CHALLENGE_SCOPES =
  "openid email profile user:org:read okou:chat:read okou:project:read okou:subscription:read okou:chat:send okou:chat:manage okou:run:cancel okou:remote:read okou:remote:connect okou:connector:read okou:connector:request";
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
  configureMcpEnvironment();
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
    iss: MCP_ISSUER,
    aud: MCP_RESOURCE,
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

async function tokenChallenge(token: string) {
  const response = await accept(listTools(token), [401]);
  return response.headers.get("www-authenticate");
}

describe("external MCP authentication and transport", () => {
  it("mcp-server-001 advertises all scopes and omits offline_access from the challenge", async () => {
    configureMcp();
    const [metadata, unauthenticated] = await Promise.all([
      accept(client.metadata(), [200]),
      accept(listTools(), [401]),
    ]);

    expect(metadata.body).toMatchObject({
      resource: MCP_RESOURCE,
      authorization_servers: [MCP_ISSUER],
      scopes_supported: [...CHALLENGE_SCOPES.split(" "), "offline_access"],
    });
    const challenge = unauthenticated.headers.get("www-authenticate");
    expect(challenge).toContain(`resource_metadata="${METADATA_URL}"`);
    expect(challenge).toContain(`scope="${CHALLENGE_SCOPES}"`);
    expect(unauthenticated.headers.get("cache-control")).toBe("no-store");
  });

  it("mcp-server-002 requires the public resource audience", async () => {
    const identity = await member();
    const unbound = accessToken(identity, { claims: { aud: undefined } });
    const debug = accessToken(identity, {
      claims: { aud: "https://debug.okou.ai/mcp" },
    });
    await expect(tokenChallenge(unbound)).resolves.toContain(
      'error="invalid_token"',
    );
    await expect(tokenChallenge(debug)).resolves.toContain(
      'error="invalid_token"',
    );
  });

  it("mcp-server-007 rejects a token whose subject is not a user", async () => {
    const identity = await member();
    const denied = await accept(
      listTools(accessToken(identity, { claims: { sub: "machine_client" } })),
      [403],
    );
    expect(denied.body).toStrictEqual({ error: "access_denied" });
  });

  it("mcp-server-008 rejects an expired token", async () => {
    const identity = await member();
    const expired = accessToken(identity, { claims: { exp: 1 } });
    await expect(tokenChallenge(expired)).resolves.toContain(
      'error="invalid_token"',
    );
  });

  it("mcp-server-010 rejects a signed token with the generic JWT type", async () => {
    const identity = await member();
    const jwt = accessToken(identity, { type: "JWT" });
    await expect(tokenChallenge(jwt)).resolves.toContain(
      'error="invalid_token"',
    );
  });

  it("mcp-server-012 rejects a token with a tampered signature", async () => {
    const identity = await member();
    const [header, payload] = accessToken(identity).split(".");
    const zeroSignature = Buffer.alloc(256).toString("base64url");
    const challenge = await tokenChallenge(
      `${header}.${payload}.${zeroSignature}`,
    );
    expect(challenge).toContain(`resource_metadata="${METADATA_URL}"`);
    expect(challenge).toContain('error="invalid_token"');
  });

  it("mcp-server-015 rejects a token for an organization the user does not belong to", async () => {
    const identity = await member();
    const denied = await accept(
      listTools(
        accessToken(identity, { claims: { org_id: `org_${randomUUID()}` } }),
      ),
      [403],
    );
    expect(denied.body).toStrictEqual({ error: "access_denied" });
  });

  it("mcp-server-017 rejects a removed member once the membership cache expires", async () => {
    const identity = await member();
    const token = accessToken(identity);
    await accept(listTools(token), [200]);
    await store.set(deleteOrgMembership$, identity, context.signal);
    mockNow(now() + 61_000);
    const denied = await accept(listTools(token), [403]);
    expect(denied.body).toStrictEqual({ error: "access_denied" });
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

    await accept(listTools(token), [200]);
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

function captureMcpEvents() {
  const reports: unknown[] = [];
  server.use(
    http.post("https://api.clerk.com/v1/mcp_events", async ({ request }) => {
      reports.push(await request.json());
      return new HttpResponse(null, { status: 204 });
    }),
  );
  return reports;
}

describe("Clerk MCP tools and analytics", () => {
  it("discovers and calls the scoped device tools through Clerk without a standalone session", async () => {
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

  it("checks the signed organization, issuer and tool scopes", async () => {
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
        accessToken(identity, {
          claims: { iss: "https://other.example.test" },
        }),
      ),
      [401, 403],
    );
  });

  it("attributes an actual scoped tool call to its Clerk user and OAuth client without sending the bearer or result", async () => {
    const identity = await member();
    const reports = captureMcpEvents();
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
