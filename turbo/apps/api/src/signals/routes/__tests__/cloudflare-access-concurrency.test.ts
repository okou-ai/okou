import { randomUUID } from "node:crypto";

import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { featureSwitchesRoutes } from "../feature-switches";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";

const context = testContext();
const clerkDirectory = createStore();

interface Actor {
  readonly userId: string;
  readonly orgId: string;
  readonly role: "org:admin" | "org:member";
}

function headersOf(actor: Actor) {
  return { authorization: `Bearer clerk-session-${actor.userId}` };
}

/**
 * Clerk resolves each bearer session to the identity it was issued for. Each
 * sign-in adds its session in front of the ones the case already issued; the
 * shared mocks are reset between cases.
 */
function signedIn(role: Actor["role"], orgId = `org_${randomUUID()}`): Actor {
  const actor = { userId: `user_${randomUUID()}`, orgId, role };
  const authorization = headersOf(actor).authorization;
  const issued =
    context.mocks.clerk.authenticateRequest.getMockImplementation();
  context.mocks.clerk.authenticateRequest.mockImplementation(
    (request: unknown) => {
      const header =
        request instanceof Request
          ? (request.headers.get("authorization") ?? "")
          : "";
      if (header === authorization) {
        return Promise.resolve({
          isAuthenticated: true,
          toAuth: () => {
            return {
              userId: actor.userId,
              orgId: actor.orgId,
              orgRole: actor.role,
            };
          },
        });
      }
      if (issued) {
        return issued(request);
      }
      return Promise.resolve({
        isAuthenticated: false,
        toAuth: () => {
          return null;
        },
      });
    },
  );
  return actor;
}

const configs = () => {
  return setupApp({ context, routes: cloudflareAccessRoutes })(
    cloudflareAccessContract,
  );
};
const featureSwitches = () => {
  return setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
};

function registerActorSession(actor: Actor): Actor {
  const authorization = headersOf(actor).authorization;
  const issued =
    context.mocks.clerk.authenticateRequest.getMockImplementation();
  context.mocks.clerk.authenticateRequest.mockImplementation(
    (request: unknown) => {
      const header =
        request instanceof Request
          ? (request.headers.get("authorization") ?? "")
          : "";
      if (header === authorization) {
        return Promise.resolve({
          isAuthenticated: true,
          toAuth: () => {
            return {
              userId: actor.userId,
              orgId: actor.orgId,
              orgRole: actor.role,
            };
          },
        });
      }
      if (issued) {
        return issued(request);
      }
      return Promise.resolve({
        isAuthenticated: false,
        toAuth: () => {
          return null;
        },
      });
    },
  );
  return actor;
}

async function seedActor(role: Actor["role"], orgId = `org_${randomUUID()}`) {
  const actor: Actor = { userId: `user_${randomUUID()}`, orgId, role };
  await clerkDirectory.set(
    seedOrgMembership$,
    {
      orgId: actor.orgId,
      userId: actor.userId,
      role: role === "org:admin" ? "admin" : "member",
    },
    context.signal,
  );
  registerActorSession(actor);
  await accept(
    featureSwitches().update({
      headers: headersOf(actor),
      body: { switches: { [FeatureSwitchKey.RemoteDevices]: false } },
    }),
    [200],
  );
  return actor;
}

function configBody(
  id: string,
  scope: "personal" | "organization",
  name = `Access ${randomUUID().slice(0, 8)}`,
) {
  return {
    id,
    name,
    scope,
    credentials: {
      clientId: `client-${randomUUID()}`,
      clientSecret: `secret-${randomUUID()}`,
    },
  };
}

async function listConfigs(actor: Actor) {
  const listed = await accept(
    configs().list({ headers: headersOf(actor), query: { view: "scoped" } }),
    [200],
  );
  return listed.body.configs;
}

function createRequest(actor: Actor, body: ReturnType<typeof configBody>) {
  return configs().create({
    headers: headersOf(actor),
    query: { view: "scoped" },
    body,
  });
}

async function raceCreates(
  first: Actor,
  second: Actor,
  scope: "personal" | "organization",
) {
  const configId = randomUUID();
  const bodies = new Map([
    [first, configBody(configId, scope, "First Access")],
    [second, configBody(configId, scope, "Second Access")],
  ]);
  const results = await Promise.all(
    [first, second].map(async (actor) => {
      const body = bodies.get(actor);
      if (!body) {
        throw new Error("Expected a prepared configuration body");
      }
      const response = await accept(createRequest(actor, body), [201, 409]);
      return { actor, body, response };
    }),
  );
  const winner = results.find((result) => {
    return result.response.status === 201;
  });
  const loser = results.find((result) => {
    return result.response.status === 409;
  });
  if (!winner || !loser) {
    throw new Error("Expected exactly one winner and one loser");
  }
  return { configId, winner, loser };
}

async function raceCreatesAndReplay(
  first: Actor,
  second: Actor,
  scope: "personal" | "organization",
) {
  const { configId, winner, loser } = await raceCreates(first, second, scope);
  const replay = await accept(createRequest(loser.actor, loser.body), [409]);
  return {
    configId,
    winnerName: winner.body.name,
    observed: {
      loser: loser.response.body,
      replay: replay.body,
      winnerConfigs: await listConfigs(winner.actor),
      loserConfigs: await listConfigs(loser.actor),
    },
  };
}

function expectedRace(
  configId: string,
  winnerName: string,
  scope: "personal" | "organization",
) {
  return {
    loser: {
      error: {
        code: "CLOUDFLARE_ACCESS_RESOURCE_ID_CONFLICT",
        message:
          "This resource ID cannot be used for this Cloudflare Access configuration.",
      },
    },
    replay: { error: { code: "CLOUDFLARE_ACCESS_RESOURCE_ID_CONFLICT" } },
    winnerConfigs: [{ id: configId, name: winnerName, scope }],
    loserConfigs: [],
  };
}

describe("Cloudflare Access concurrency", () => {
  it("cloudflare-access-concurrency-001 competing members of one workspace cannot both own one personal configuration ID", async () => {
    const first = signedIn("org:admin");
    const second = signedIn("org:admin", first.orgId);

    const race = await raceCreatesAndReplay(first, second, "personal");

    expect(race.observed).toMatchObject(
      expectedRace(race.configId, race.winnerName, "personal"),
    );
  });

  it("cloudflare-access-concurrency-002 competing workspaces cannot both own one organization configuration ID", async () => {
    const first = signedIn("org:admin");
    const second = signedIn("org:admin");

    const race = await raceCreatesAndReplay(first, second, "organization");

    expect(race.observed).toMatchObject(
      expectedRace(race.configId, race.winnerName, "organization"),
    );
  });

  it(
    "cloudflare-access-concurrency-025 keeps the first personal same-ID creation immutable across concurrent requests and changed-payload replays",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      useSecretKmsProbe();
      const owner = await seedActor("org:admin");
      const member = await seedActor("org:member", owner.orgId);

      context.mocks.ably.publish.mockRejectedValue(
        new Error("Realtime unavailable"),
      );
      const configId = randomUUID();
      const firstBody = configBody(configId, "personal", "Personal First");
      const secondBody = configBody(configId, "personal", "Personal Second");
      const [resA, resB] = await Promise.all([
        accept(createRequest(owner, firstBody), [201, 204]),
        accept(createRequest(owner, secondBody), [201, 204]),
      ]);
      const winnerEntry =
        resA.status === 201
          ? { body: firstBody, response: resA }
          : { body: secondBody, response: resB };
      const otherStatus = resA.status === 201 ? resB.status : resA.status;
      expect(winnerEntry.response.status).toBe(201);
      expect(otherStatus).toBe(204);
      if (winnerEntry.response.status !== 201) {
        throw new Error("Expected winning 201 response");
      }
      expect(winnerEntry.response.body).toMatchObject({
        id: configId,
        name: winnerEntry.body.name,
        scope: "personal",
        revision: 1,
        generation: 1,
        sshHosts: [],
      });
      expect(JSON.stringify(winnerEntry.response.body)).not.toContain(
        winnerEntry.body.credentials.clientSecret,
      );

      await accept(
        createRequest(owner, configBody(configId, "personal", "Changed Retry")),
        [204],
      );
      await flushWaitUntilForTest();
      context.mocks.ably.publish.mockResolvedValue(undefined);

      await expect(listConfigs(owner)).resolves.toStrictEqual([
        winnerEntry.response.body,
      ]);
      await expect(listConfigs(member)).resolves.toStrictEqual([]);
    },
  );

  it(
    "cloudflare-access-concurrency-026 keeps the first organization same-ID creation immutable across concurrent requests and changed-payload replays",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      useSecretKmsProbe();
      const owner = await seedActor("org:admin");
      const secondAdmin = await seedActor("org:admin", owner.orgId);
      const member = await seedActor("org:member", owner.orgId);

      context.mocks.ably.publish.mockRejectedValue(
        new Error("Realtime unavailable"),
      );
      const configId = randomUUID();
      const ownerBody = configBody(configId, "organization", "Org First");
      const secondBody = configBody(configId, "organization", "Org Second");
      const [resOwner, resSecond] = await Promise.all([
        accept(createRequest(owner, ownerBody), [201, 204]),
        accept(createRequest(secondAdmin, secondBody), [201, 204]),
      ]);
      const winnerEntry =
        resOwner.status === 201
          ? { body: ownerBody, response: resOwner }
          : { body: secondBody, response: resSecond };
      const otherStatus =
        resOwner.status === 201 ? resSecond.status : resOwner.status;
      expect(winnerEntry.response.status).toBe(201);
      expect(otherStatus).toBe(204);
      if (winnerEntry.response.status !== 201) {
        throw new Error("Expected winning 201 response");
      }
      expect(winnerEntry.response.body).toMatchObject({
        id: configId,
        name: winnerEntry.body.name,
        scope: "organization",
        revision: 1,
        generation: 1,
        sshHosts: [],
      });
      expect(JSON.stringify(winnerEntry.response.body)).not.toContain(
        winnerEntry.body.credentials.clientSecret,
      );

      await accept(
        createRequest(
          secondAdmin,
          configBody(configId, "organization", "Org Changed Retry"),
        ),
        [204],
      );
      await accept(createRequest(member, winnerEntry.body), [403]);
      await flushWaitUntilForTest();
      context.mocks.ably.publish.mockResolvedValue(undefined);

      await expect(listConfigs(owner)).resolves.toStrictEqual([
        winnerEntry.response.body,
      ]);
      await expect(listConfigs(member)).resolves.toStrictEqual([
        winnerEntry.response.body,
      ]);
    },
  );
});
