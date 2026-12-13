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

function workspace() {
  const orgId = `org_${randomUUID()}`;
  const actor = (role: Actor["role"]): Actor => {
    return { userId: `user_${randomUUID()}`, orgId, role };
  };
  return { admin: actor("org:admin"), member: actor("org:member") };
}

function signIn(actor: Actor) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.role,
  );
}

const configs = () => {
  return setupApp({ context, routes: cloudflareAccessRoutes })(
    cloudflareAccessContract,
  );
};

async function createConfig(
  actor: Actor,
  scope: "personal" | "organization",
  id: string = randomUUID(),
) {
  signIn(actor);
  const created = await accept(
    configs().create({
      headers,
      query: { view: "scoped" },
      body: {
        id,
        name: `Access ${id.slice(0, 8)}`,
        scope,
        credentials: {
          clientId: `client-${randomUUID()}`,
          clientSecret: `secret-${randomUUID()}`,
        },
      },
    }),
    [201],
  );
  return created.body;
}

function preview(
  actor: Actor,
  configId: string,
  operation: "convert" | "delete",
) {
  signIn(actor);
  return configs().impactPreview({
    headers,
    params: { configId },
    query: { operation },
  });
}

describe("Cloudflare Access promotion and deletion", () => {
  it("cloudflare-access-promotion-deletion-003 previews report no impact when no hosts are bound", async () => {
    const { admin } = workspace();
    const config = await createConfig(admin, "organization");
    for (const operation of ["convert", "delete"] as const) {
      const result = await accept(preview(admin, config.id, operation), [200]);
      expect(result.body).toMatchObject({
        ownHostCount: 0,
        otherHostCount: 0,
        affectedOwners: [],
      });
    }
  });
});
