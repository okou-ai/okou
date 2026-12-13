import { randomUUID } from "node:crypto";
import { tailscaleContract } from "@okouai/api-contracts/contracts/tailscale";
import { createStore } from "ccstate";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { tailscaleRoutes } from "../tailscale";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const clerkDirectory = createStore();

interface Actor {
  readonly userId: string;
  readonly orgId: string;
  readonly role: "admin" | "member";
}

async function member(
  options: { readonly orgId?: string; readonly role?: "admin" | "member" } = {},
): Promise<Actor> {
  const actor: Actor = {
    userId: `user_${randomUUID()}`,
    orgId: options.orgId ?? `org_${randomUUID()}`,
    role: options.role ?? "member",
  };
  await clerkDirectory.set(seedOrgMembership$, actor, context.signal);
  return actor;
}

function signIn(actor: Actor) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.role === "admin" ? "org:admin" : "org:member",
  );
}
const tailscale = () => {
  return setupApp({ context, routes: tailscaleRoutes })(tailscaleContract);
};

function oauthClient() {
  return {
    clientId: `client-${randomUUID()}`,
    clientSecret: `secret-${randomUUID()}`,
  };
}

async function createConfig(
  options: {
    readonly id?: string;
    readonly scope?: "personal" | "organization";
  } = {},
) {
  const id = options.id ?? randomUUID();
  return (
    await accept(
      tailscale().create({
        headers,
        body: {
          id,
          name: `Tailnet ${id.slice(0, 8)}`,
          credentials: oauthClient(),
          tags: ["tag:okou"],
          ...(options.scope ? { scope: options.scope } : {}),
        },
      }),
      [201],
    )
  ).body;
}

async function inventory() {
  return (await accept(tailscale().list({ headers }), [200])).body;
}
describe("Tailscale configuration", () => {
  it("tailscale-034 rejects scope conversion, empty tags and malformed credentials in a config update", async () => {
    signIn(await member());
    const config = await createConfig();
    const request = setupRawAppRequest({ context, routes: tailscaleRoutes });
    const patch = (body: Record<string, unknown>) => {
      return request(`/api/tailscale/configs/${config.id}`, {
        method: "PATCH",
        headers: { ...headers, "content-type": "application/json" },
        body: JSON.stringify({ expectedRevision: 1, ...body }),
      });
    };

    const responses = await Promise.all([
      patch({ scope: "organization" }),
      patch({ tags: [] }),
      patch({
        credentials: {
          clientId: `client-${randomUUID()}`,
          clientSecret: `\nsecret-${randomUUID()}`,
        },
      }),
    ]);

    expect(
      responses.map((response) => {
        return response.status;
      }),
    ).toStrictEqual([400, 400, 400]);
    const { configs } = await inventory();
    expect(configs).toStrictEqual([
      expect.objectContaining({ id: config.id, revision: 1, generation: 1 }),
    ]);
  });

  it("tailscale-004 keeps OAuth write-only through explicit-ID replay, rename, credential replacement and delete", async () => {
    signIn(await member());
    const id = randomUUID();
    const original = oauthClient();
    const created = await accept(
      tailscale().create({
        headers,
        body: {
          id,
          name: "Tailnet",
          credentials: original,
          tags: ["tag:okou"],
        },
      }),
      [201],
    );
    const replay = oauthClient();
    const repeated = await accept(
      tailscale().create({
        headers,
        body: { id, name: "Tailnet", credentials: replay, tags: ["tag:okou"] },
      }),
      [204],
    );
    const renamed = await accept(
      tailscale().update({
        headers,
        params: { configId: id },
        body: { expectedRevision: 1, name: "Renamed tailnet" },
      }),
      [200],
    );
    const replacement = oauthClient();
    const replaced = await accept(
      tailscale().update({
        headers,
        params: { configId: id },
        body: { expectedRevision: 2, credentials: replacement },
      }),
      [200],
    );
    await accept(
      tailscale().update({
        headers,
        params: { configId: id },
        body: { expectedRevision: 2, name: "Stale rename" },
      }),
      [409],
    );
    const listed = await inventory();

    expect(created.body).toMatchObject({
      revision: 1,
      generation: 1,
      scope: "personal",
      sshHosts: [],
      vncHosts: [],
    });
    expect(repeated.status).toBe(204);
    expect(renamed.body).toMatchObject({ revision: 2, generation: 1 });
    expect(replaced.body).toMatchObject({ revision: 3, generation: 2 });
    const disclosed = JSON.stringify([
      created.body,
      renamed.body,
      replaced.body,
      listed,
    ]);
    for (const secret of [original, replay, replacement].flatMap((client) => {
      return [client.clientId, client.clientSecret];
    })) {
      expect(disclosed).not.toContain(secret);
    }
    expect(disclosed).not.toMatch(/clientId|clientSecret|credentials/u);
    expect(listed.configs).toStrictEqual([replaced.body]);

    await accept(
      tailscale().delete({
        headers,
        params: { configId: id },
        body: { expectedRevision: 3 },
      }),
      [204],
    );
  });
});
