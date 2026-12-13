import { randomUUID } from "node:crypto";
import { tailscaleContract } from "@okouai/api-contracts/contracts/tailscale";
import { createStore } from "ccstate";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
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

async function createMember(
  options: {
    readonly userId?: string;
    readonly orgId?: string;
    readonly role?: "admin" | "member";
  } = {},
): Promise<Actor> {
  const actor: Actor = {
    userId: options.userId ?? `user_${randomUUID()}`,
    orgId: options.orgId ?? `org_${randomUUID()}`,
    role: options.role ?? "member",
  };
  await clerkDirectory.set(seedOrgMembership$, actor, context.signal);
  return actor;
}

function signIn(actor: Actor): void {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.role === "admin" ? "org:admin" : "org:member",
  );
}
const tailscale = () => {
  return setupApp({ context, routes: tailscaleRoutes })(tailscaleContract);
};

async function createConfig(
  options: { readonly scope?: "personal" | "organization" } = {},
) {
  const id = randomUUID();
  return (
    await accept(
      tailscale().create({
        headers,
        body: {
          id,
          name: `Tailnet ${id.slice(0, 8)}`,
          credentials: {
            clientId: `client-${randomUUID()}`,
            clientSecret: `secret-${randomUUID()}`,
          },
          tags: ["tag:okou"],
          ...(options.scope ? { scope: options.scope } : {}),
        },
      }),
      [201],
    )
  ).body;
}

describe("Tailscale configuration parity", () => {
  it("tailscale-parity-003 allows another current admin to adopt shared configuration but hides the resulting Personal configuration from its former creator", async () => {
    const creator = await createMember({ role: "admin" });
    const secondAdmin = await createMember({
      orgId: creator.orgId,
      role: "admin",
    });

    signIn(creator);
    const shared = await createConfig({ scope: "organization" });

    signIn(secondAdmin);

    const preview = await accept(
      tailscale().impactPreview({
        headers,
        params: { configId: shared.id },
        query: { operation: "convert" },
      }),
      [200],
    );
    const converted = await accept(
      tailscale().convertToPersonal({
        headers,
        params: { configId: shared.id },
        body: {
          expectedRevision: shared.revision,
          impactSnapshot: preview.body.impactSnapshot,
        },
      }),
      [200],
    );
    expect(converted.body.scope).toBe("personal");
    expect(converted.body.revision).toBe(2);

    signIn(creator);
    const creatorConfigs = await accept(tailscale().list({ headers }), [200]);
    expect(creatorConfigs.body.configs).toStrictEqual([]);

    await accept(
      tailscale().convertToOrganization({
        headers,
        params: { configId: shared.id },
        body: { expectedRevision: 2 },
      }),
      [404],
    );

    signIn(secondAdmin);
    const promoted = await accept(
      tailscale().convertToOrganization({
        headers,
        params: { configId: shared.id },
        body: { expectedRevision: 2 },
      }),
      [200],
    );
    expect(promoted.body.scope).toBe("organization");
  });
});
