import { randomUUID } from "node:crypto";

import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

interface Actor {
  readonly userId: string;
  readonly orgId: string;
  readonly role: "org:admin" | "org:member";
}

function actor(role: Actor["role"], orgId = `org_${randomUUID()}`): Actor {
  return { userId: `user_${randomUUID()}`, orgId, role };
}

function signIn(user: Actor) {
  createRouteMocks(context).clerk.session(user.userId, user.orgId, user.role);
}

const configs = () => {
  return setupApp({ context, routes: cloudflareAccessRoutes })(
    cloudflareAccessContract,
  );
};

function accessCredentials() {
  return {
    clientId: `client-${randomUUID()}`,
    clientSecret: `secret-${randomUUID()}`,
  };
}

async function createConfig(
  user: Actor,
  scope: "personal" | "organization",
  id: string = randomUUID(),
) {
  signIn(user);
  const created = await accept(
    configs().create({
      headers,
      query: { view: "scoped" },
      body: {
        id,
        name: `Access ${id.slice(0, 8)}`,
        scope,
        credentials: accessCredentials(),
      },
    }),
    [201],
  );
  return created.body;
}

async function listConfigs(user: Actor) {
  signIn(user);
  const listed = await accept(
    configs().list({ headers, query: { view: "scoped" } }),
    [200],
  );
  return listed.body.configs;
}

describe("Cloudflare Access owner configuration", () => {
  it("cloudflare-access-012 a second workspace user cannot reuse or reach another user's configuration ID", async () => {
    const owner = actor("org:admin");
    const other = actor("org:admin", owner.orgId);
    const config = await createConfig(owner, "personal");

    signIn(other);
    const conflict = await accept(
      configs().create({
        headers,
        query: { view: "scoped" },
        body: {
          id: config.id,
          name: "Borrowed Access",
          scope: "personal",
          credentials: accessCredentials(),
        },
      }),
      [409],
    );
    expect(conflict.body.error).toMatchObject({
      code: "CLOUDFLARE_ACCESS_RESOURCE_ID_CONFLICT",
      message:
        "This resource ID cannot be used for this Cloudflare Access configuration.",
    });
    await expect(listConfigs(other)).resolves.toStrictEqual([]);
    signIn(other);
    await accept(
      configs().update({
        headers,
        query: { view: "scoped" },
        params: { configId: config.id },
        body: { expectedRevision: 1, name: "Taken over" },
      }),
      [404],
    );
    await accept(
      configs().delete({
        headers,
        query: { view: "scoped" },
        params: { configId: config.id },
        body: { expectedRevision: 1 },
      }),
      [404],
    );
  });
});
