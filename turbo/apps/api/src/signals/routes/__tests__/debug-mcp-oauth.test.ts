import { randomUUID } from "node:crypto";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { beforeEach, describe, expect, it } from "vitest";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { authMeRoutes } from "../auth-me";
import { orgReadRoutes } from "../org-read";
import { useClerkMembershipHttp } from "./helpers/clerk-http";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import {
  deleteOrgMembership$,
  seedOrgMembership$,
} from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const client = setupApp({ context, routes: authMeRoutes })(authContract);
const resource = "https://debug.okou.ai/mcp";
// Same synthetic Staff identity as the phase timing route tests.
const staffOrg = "org_run_phase_timing_staff_0ajLKH";
const membershipsUrl = `https://api.clerk.com/v1/organizations/${staffOrg}/memberships`;

async function member(orgId = staffOrg) {
  const store = createStore();
  const identity = { userId: `user_${randomUUID()}`, orgId };
  await store.set(
    seedOrgMembership$,
    { ...identity, role: "member" },
    context.signal,
  );
  const sign = createMcpWebApi(context).authorize({
    ...identity,
    email: "member@example.test",
    orgRole: "org:member",
  });
  const headers = (claims: Record<string, unknown> = {}) => {
    const token = sign({ aud: resource, scope: "okou:debug:read", ...claims });
    return { authorization: "Bearer " + token };
  };
  return { store, identity, headers };
}

const modes = ["false", "true"] as const;
describe.each(modes)("Debug MCP Staff (Clerk=%s)", (enabled) => {
  beforeEach(() => {
    mockEnv("MCP_CLERK_ENABLED", enabled);
    mockEnv(
      "CLERK_PUBLISHABLE_KEY",
      "pk_test_" + Buffer.from("clerk.mcp.example.test$").toString("base64url"),
    );
  });
  it("debug-mcp-001 returns only the member's identity and rejects the same grant after removal", async () => {
    const { store, identity, headers } = await member();
    const request = { headers: headers() };
    const response = await accept(client.debugMcp(request), [200]);
    expect(response.body).toStrictEqual(identity);
    expect(response.headers.get("cache-control")).toBe("no-store");

    const token = request.headers.authorization.slice("Bearer ".length);
    await accept(
      client.debugMcp({ headers: { authorization: `bearer   ${token}` } }),
      [200],
    );
    await accept(
      client.debugMcp({ headers: { authorization: `Basic ${token}` } }),
      [401],
    );

    await store.set(deleteOrgMembership$, identity, context.signal);
    await accept(client.debugMcp(request), [401]);
  });

  it("debug-mcp-002 rejects a live member of a non-Staff workspace", async () => {
    const { headers } = await member(`org_${randomUUID()}`);
    const response = await client.debugMcp({ headers: headers() });
    expect(response.status).toBe(401);
  });

  it("debug-mcp-003 requires the dedicated scope and sole audience", async () => {
    const { headers } = await member();
    for (const claims of [
      { iss: "https://different.example.test" },
      { aud: undefined },
      { aud: "https://admin.okou.ai/mcp" },
      { aud: [resource, "https://api.okou.ai/mcp"] },
    ]) {
      const response = await client.debugMcp({ headers: headers(claims) });
      expect(response.status).toBe(401);
    }
    await accept(
      client.debugMcp({ headers: headers({ scope: "okou:admin:read" }) }),
      [403],
    );
    await accept(
      client.debugMcp({
        headers: headers({
          aud: [resource],
          scope: undefined,
          scp: ["okou:debug:read"],
        }),
      }),
      [200],
    );
  });

  it("debug-mcp-004 separates browser, directory and Debug credentials", async () => {
    const { headers, identity } = await member();
    createRouteMocks(context).clerk.session(
      identity.userId,
      identity.orgId,
      "org:member",
    );
    const browser = await client.debugMcp({
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(browser.status).toBe(401);
    await accept(client.me({ headers: headers() }), [401]);
    const directory = setupApp({ context, routes: orgReadRoutes })(
      orgMembersContract,
    );
    await accept(
      directory.members({ headers: headers(), query: { view: "members" } }),
      [401],
    );
  });

  it("debug-mcp-005 distinguishes exhausted Clerk retries from member removal", async () => {
    const { headers } = await member();
    useClerkMembershipHttp();
    context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
      options?.signal?.throwIfAborted();
      return Promise.resolve();
    });
    let reads = 0;
    server.use(
      http.get(membershipsUrl, () => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({ errors: [] }, { status: 503 });
        }
        // MSW's HttpResponse.error() emits "Failed to fetch", which our Clerk reads do not retry.
        return new HttpResponse(
          new ReadableStream({
            start(controller) {
              controller.error(new TypeError("fetch failed"));
            },
          }),
        );
      }),
    );
    const response = await accept(
      client.debugMcp({ headers: headers() }),
      [503],
    );
    expect(reads).toBe(3);
    expect(response.headers.get("cache-control")).toBe("no-store");
  });

  it("debug-mcp-006 reports membership throttling only for grants with Debug access", async () => {
    const { headers } = await member();
    useClerkMembershipHttp();
    let reads = 0;
    server.use(
      http.get(membershipsUrl, () => {
        reads += 1;
        return HttpResponse.json(
          { errors: [] },
          { status: 429, headers: { "Retry-After": "7" } },
        );
      }),
    );
    await accept(
      client.debugMcp({ headers: headers({ scope: "openid" }) }),
      [403],
    );
    expect(reads).toBe(0);

    const response = await accept(
      client.debugMcp({ headers: headers() }),
      [503],
    );
    expect(reads).toBe(1);
    expect(response.headers.get("retry-after")).toBe("7");
  });
});
