import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import {
  orgMembersContract,
  orgInviteContract,
} from "@okouai/api-contracts/contracts/org-member-routes";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { orgReadRoutes } from "../org-read";
import { orgMembersRoutes } from "../org-members";
import { orgInviteRoutes } from "../org-invite";
import {
  seedOrgMembership$,
  deleteOrgMembership$,
} from "./helpers/org-membership";

const context = testContext();

const resource = "https://admin.okou.ai/mcp";
const scopes = "okou:admin:read okou:admin:write";
const keys = generateKeyPairSync("rsa", { modulusLength: 2048 });
const keyId = randomUUID();

const members = () => {
  return setupApp({ context, routes: [...orgReadRoutes, ...orgMembersRoutes] })(
    orgMembersContract,
  );
};

async function workspace() {
  const identity = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  context.mocks.clerk.directoryHttp.mockReturnValue(true);
  const store = createStore();
  await store.set(
    seedOrgMembership$,
    {
      ...identity,
      role: "admin",
      name: "Admin MCP workspace",
      slug: "test-admin",
    },
    context.signal,
  );
  const writes: string[] = [];
  const base = "https://api.clerk.com/v1";
  const colleague = `user_${randomUUID()}`;
  function users(request: Request) {
    const query = new URL(request.url).searchParams;
    if (query.get("email_address") === "colleague@example.test") {
      return [{ object: "user", id: colleague }];
    }
    return query.get("user_id") === identity.userId
      ? [{ object: "user", id: identity.userId }]
      : [];
  }
  server.use(
    http.get(`${base}/users`, ({ request }) => {
      return HttpResponse.json(users(request));
    }),
    http.get(`${base}/users/count`, ({ request }) => {
      return HttpResponse.json({
        object: "total_count",
        total_count: users(request).length,
      });
    }),
    http.patch(
      `${base}/organizations/:orgId/memberships/:userId`,
      async ({ request, params }) => {
        writes.push(request.url);
        const body: unknown = await request.json();
        if (
          params.orgId !== identity.orgId ||
          params.userId !== colleague ||
          typeof body !== "object" ||
          !body ||
          !("role" in body) ||
          body.role !== "org:admin"
        ) {
          return new HttpResponse(null, { status: 400 });
        }
        return HttpResponse.json({
          object: "organization_membership",
          id: "orgmem_colleague",
          role: body.role,
          organization: { object: "organization", id: identity.orgId },
          public_user_data: { user_id: colleague },
        });
      },
    ),
    http.delete(
      `${base}/organizations/:orgId/memberships/:userId`,
      ({ request }) => {
        writes.push(request.url);
        return new HttpResponse(null, { status: 403 });
      },
    ),
    http.post(`${base}/organizations/:orgId/invitations`, ({ request }) => {
      writes.push(request.url);
      return new HttpResponse(null, { status: 403 });
    }),
    http.get("https://api.clerk.com/v1/jwks", () => {
      return HttpResponse.json({
        keys: [
          {
            ...keys.publicKey.export({ format: "jwk" }),
            kid: keyId,
            alg: "RS256",
            use: "sig",
          },
        ],
      });
    }),
  );
  return { ...identity, store, writes, colleague };
}

function token(
  identity: { userId: string; orgId: string },
  claims: Record<string, unknown> = {},
) {
  const seconds = Math.floor(now() / 1000);
  const encode = (value: Record<string, unknown>) => {
    return Buffer.from(JSON.stringify(value)).toString("base64url");
  };
  const input = `${encode({ alg: "RS256", typ: "at+jwt", kid: keyId })}.${encode(
    {
      iss: "https://clerk.example.test",
      aud: resource,
      sub: identity.userId,
      org_id: identity.orgId,
      client_id: "https://api.okou.ai/api/oauth/mcp/client-metadata/okou.json",
      scope: scopes,
      iat: seconds,
      nbf: seconds - 1,
      exp: seconds + 3600,
      ...claims,
    },
  )}`;
  return (
    input +
    "." +
    sign("RSA-SHA256", Buffer.from(input), keys.privateKey).toString(
      "base64url",
    )
  );
}

function headers(bearer: string) {
  return { authorization: "Bearer " + bearer };
}

describe("organization-admin MCP OAuth admission", () => {
  it("org-admin-oauth-001 reads the directory for the administrator of the token-bound organization", async () => {
    const identity = await workspace();
    const response = await accept(
      members().members({
        headers: headers(token(identity)),
        query: { view: "members" },
      }),
      [200],
    );
    expect(response.body).toMatchObject({
      role: "admin",
      members: [
        expect.objectContaining({ userId: identity.userId, role: "admin" }),
      ],
    });
  });

  it("org-admin-oauth-002 admits a scoped role update through the existing member service", async () => {
    const identity = await workspace();
    const response = await accept(
      members().updateRole({
        headers: headers(token(identity)),
        body: { email: "colleague@example.test", role: "admin" },
      }),
      [200],
    );
    expect(identity.writes).toStrictEqual([
      `https://api.clerk.com/v1/organizations/${identity.orgId}/memberships/${identity.colleague}`,
    ]);
    expect(response.body).toStrictEqual({
      message: "Updated role for colleague@example.test",
    });
  });

  it("org-admin-oauth-003 rejects member changes and invitations with a read-only grant", async () => {
    const identity = await workspace();
    const auth = headers(token(identity, { scope: "okou:admin:read" }));
    await accept(
      members().updateRole({
        headers: auth,
        body: { email: "colleague@example.test", role: "admin" },
      }),
      [403],
    );
    const invite = setupApp({ context, routes: orgInviteRoutes })(
      orgInviteContract,
    );
    await accept(
      invite.invite({
        headers: auth,
        body: { email: "new@example.test", role: "member" },
      }),
      [403],
    );
    expect(identity.writes).toStrictEqual([]);
  });

  it("org-admin-oauth-004 rechecks live authority after demotion without waiting for the membership cache", async () => {
    const identity = await workspace();
    const auth = headers(token(identity));
    await accept(
      members().members({ headers: auth, query: { view: "members" } }),
      [200],
    );
    await identity.store.set(
      seedOrgMembership$,
      { ...identity, role: "member" },
      context.signal,
    );
    await accept(
      members().members({ headers: auth, query: { view: "members" } }),
      [403],
    );
    await accept(
      members().removeMember({
        headers: auth,
        body: { email: "colleague@example.test" },
      }),
      [403],
    );
    expect(identity.writes).toStrictEqual([]);
  });

  it("org-admin-oauth-005 denies a removed actor with the same still-valid OAuth token", async () => {
    const identity = await workspace();
    const auth = headers(token(identity));
    await accept(
      members().members({ headers: auth, query: { view: "members" } }),
      [200],
    );
    await identity.store.set(deleteOrgMembership$, identity, context.signal);
    const response = await members().members({
      headers: auth,
      query: { view: "members" },
    });
    expect(response.status).toBe(401);
  });

  it.each([{ aud: "https://api.okou.ai/mcp" }, { org_id: "org_foreign" }])(
    "org-admin-oauth-006 rejects a mismatched audience or foreign organization",
    async (claims) => {
      const identity = await workspace();
      const response = await members().members({
        headers: headers(token(identity, claims)),
        query: { view: "members" },
      });
      expect(response.status).toBe(401);
    },
  );

  it("org-admin-oauth-007 does not admit an admin grant to unrelated organization endpoints", async () => {
    const identity = await workspace();
    const organizations = setupApp({ context, routes: orgReadRoutes })(
      orgContract,
    );
    const response = await organizations.get({
      headers: headers(token(identity)),
    });
    expect(response.status).toBe(401);
  });
});
