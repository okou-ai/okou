import { randomUUID } from "node:crypto";
import {
  tailscaleContract,
  type TailscaleConfig,
  type UpdateTailscaleRequest,
} from "@okouai/api-contracts/contracts/tailscale";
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

async function person(
  role: Actor["role"],
  orgId = `org_${randomUUID()}`,
): Promise<Actor> {
  const actor = { userId: `user_${randomUUID()}`, orgId, role };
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

function tailscale() {
  return setupApp({ context, routes: tailscaleRoutes })(tailscaleContract);
}

async function createSharedConfig(
  actor: Actor,
  name = "Shared private network",
): Promise<TailscaleConfig> {
  signIn(actor);
  const id = randomUUID();
  const response = await accept(
    tailscale().create({
      headers,
      body: {
        id,
        name,
        scope: "organization",
        credentials: {
          clientId: `client-${randomUUID()}`,
          clientSecret: `secret-${randomUUID()}`,
        },
        tags: ["tag:prod", "tag:ci"],
      },
    }),
    [201],
  );
  return response.body;
}

async function listConfigs(actor: Actor): Promise<readonly TailscaleConfig[]> {
  signIn(actor);
  return (await accept(tailscale().list({ headers }), [200])).body.configs;
}

function updateConfig(configId: string, body: UpdateTailscaleRequest) {
  return accept(
    tailscale().update({ headers, params: { configId }, body }),
    [200, 409],
  );
}

/** Sends two identical concurrent edits and separates the winner from the loser. */
async function raceIdenticalEdits(
  actor: Actor,
  configId: string,
  body: UpdateTailscaleRequest,
) {
  signIn(actor);
  const responses = await Promise.all([
    updateConfig(configId, body),
    updateConfig(configId, body),
  ]);
  const winner = responses.find((response) => {
    return response.status === 200;
  });
  const loser = responses.find((response) => {
    return response.status === 409;
  });
  if (winner?.status !== 200 || loser?.status !== 409) {
    throw new Error(
      `Expected one 200 and one 409, received ${responses
        .map((response) => {
          return response.status;
        })
        .join(", ")}`,
    );
  }
  return { winner: winner.body, loserCode: loser.body.error.code };
}

describe("Tailscale metadata concurrency", () => {
  it("tailscale-metadata-concurrency-004 commits one concurrent rename for the same revision", async () => {
    const admin = await person("admin");
    const config = await createSharedConfig(admin);

    const { winner, loserCode } = await raceIdenticalEdits(admin, config.id, {
      expectedRevision: config.revision,
      name: "Renamed private network",
    });

    expect(winner).toMatchObject({
      name: "Renamed private network",
      tags: ["tag:prod", "tag:ci"],
      revision: config.revision + 1,
      generation: config.generation,
    });
    expect(loserCode).toBe("TAILSCALE_REVISION_CONFLICT");
    await expect(listConfigs(admin)).resolves.toStrictEqual([winner]);
  });

  it("tailscale-metadata-concurrency-005 commits one concurrent tag reorder for the same revision", async () => {
    const admin = await person("admin");
    const config = await createSharedConfig(admin);

    const { winner, loserCode } = await raceIdenticalEdits(admin, config.id, {
      expectedRevision: config.revision,
      tags: ["tag:ci", "tag:prod"],
    });

    expect(winner).toMatchObject({
      tags: ["tag:ci", "tag:prod"],
      revision: config.revision + 1,
      generation: config.generation,
    });
    expect(loserCode).toBe("TAILSCALE_REVISION_CONFLICT");
    await expect(listConfigs(admin)).resolves.toStrictEqual([winner]);
  });
});
