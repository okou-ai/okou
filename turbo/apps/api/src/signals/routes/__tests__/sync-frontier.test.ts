import { randomUUID } from "node:crypto";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { syncFrontierContract } from "@okouai/api-contracts/contracts/sync-frontier";
import { v7 } from "uuid";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadRoutes } from "../chat-threads";
import { projectRoutes } from "../projects";
import { syncFrontierRoutes } from "../sync-frontier";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function readFrontier(
  actor: ApiTestUser,
  query: {
    chatThreads?: number;
    projects?: number;
    artifacts?: number;
    artifactFavorites?: number;
    connectorAccounts?: number;
    connectorPermissions?: number;
    devices?: number;
  } = {},
) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const client = setupApp({ context, routes: syncFrontierRoutes })(
    syncFrontierContract,
  );
  return client.read({ headers, query });
}

async function createProject(actor: ApiTestUser, name: string) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const id = v7();
  const client = setupApp({ context, routes: projectRoutes })(projectsContract);
  await accept(
    client.create({ headers, body: { id, eventId: id, name } }),
    [201],
  );
}

async function createChatThread(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const client = setupApp({ context, routes: chatThreadRoutes })(
    chatThreadsContract,
  );
  await accept(
    client.create({ headers, body: { clientThreadId: randomUUID() } }),
    [201],
  );
}

test("returns snapshot for cold empty member and upToDate when all cursors match headSeq", async () => {
  const owner = bdd.user();
  const cold = await accept(readFrontier(owner), [200]);

  expect(cold.headers.get("cache-control")).toBe("private, no-store");
  expect(cold.body).toStrictEqual({
    userId: owner.userId,
    orgId: owner.orgId,
    chatThreads: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      latestEventId: null,
      hasTail: false,
    },
    projects: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      latestEventId: null,
      hasTail: false,
    },
    artifacts: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      hasTail: true,
    },
    artifactFavorites: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      hasTail: true,
    },
    connectorAccounts: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      hasTail: true,
    },
    connectorPermissions: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      hasTail: true,
    },
    devices: {
      action: "snapshot",
      headSeq: 0,
      url: null,
      throughSeq: 0,
      hasTail: true,
    },
  });

  const warm = await accept(
    readFrontier(owner, {
      chatThreads: 0,
      projects: 0,
      artifacts: 0,
      artifactFavorites: 0,
      connectorAccounts: 0,
      connectorPermissions: 0,
      devices: 0,
    }),
    [200],
  );
  expect(warm.body).toStrictEqual({
    userId: owner.userId,
    orgId: owner.orgId,
    chatThreads: { action: "upToDate", headSeq: 0 },
    projects: { action: "upToDate", headSeq: 0 },
    artifacts: { action: "upToDate", headSeq: 0 },
    artifactFavorites: { action: "upToDate", headSeq: 0 },
    connectorAccounts: { action: "upToDate", headSeq: 0 },
    connectorPermissions: { action: "upToDate", headSeq: 0 },
    devices: { action: "upToDate", headSeq: 0 },
  });
});

test("reports delta only for streams that advanced and keeps untouched streams upToDate", async () => {
  const owner = bdd.user();
  bdd.acceptStorageWrites();

  await connectors.connectManualGrant(owner, "gitlab", "api-token", {
    accessToken: randomUUID(),
  });
  await createProject(owner, "Frontier Project");
  await createChatThread(owner);

  const afterMutations = await accept(
    readFrontier(owner, {
      chatThreads: 0,
      projects: 0,
      artifacts: 0,
      artifactFavorites: 0,
      connectorAccounts: 0,
      connectorPermissions: 0,
      devices: 0,
    }),
    [200],
  );

  expect(afterMutations.body.chatThreads.action).toBe("delta");
  expect(afterMutations.body.chatThreads.headSeq).toBeGreaterThan(0);
  expect(afterMutations.body.projects.action).toBe("delta");
  expect(afterMutations.body.projects.headSeq).toBeGreaterThan(0);
  expect(afterMutations.body.connectorAccounts.action).toBe("delta");
  expect(afterMutations.body.connectorAccounts.headSeq).toBeGreaterThan(0);

  expect(afterMutations.body.artifacts).toStrictEqual({
    action: "upToDate",
    headSeq: 0,
  });
  expect(afterMutations.body.artifactFavorites).toStrictEqual({
    action: "upToDate",
    headSeq: 0,
  });
  expect(afterMutations.body.connectorPermissions).toStrictEqual({
    action: "upToDate",
    headSeq: 0,
  });
  expect(afterMutations.body.devices).toStrictEqual({
    action: "upToDate",
    headSeq: 0,
  });

  const caughtUp = await accept(
    readFrontier(owner, {
      chatThreads: afterMutations.body.chatThreads.headSeq,
      projects: afterMutations.body.projects.headSeq,
      artifacts: 0,
      artifactFavorites: 0,
      connectorAccounts: afterMutations.body.connectorAccounts.headSeq,
      connectorPermissions: 0,
      devices: 0,
    }),
    [200],
  );

  expect(caughtUp.body.chatThreads.action).toBe("upToDate");
  expect(caughtUp.body.projects.action).toBe("upToDate");
  expect(caughtUp.body.connectorAccounts.action).toBe("upToDate");
});

test("returns a presigned R2 snapshot url for cold project stream when projects exist", async () => {
  const owner = bdd.user();
  bdd.acceptStorageWrites();
  await createProject(owner, "Snapshot Project");

  const cold = await accept(readFrontier(owner), [200]);

  expect(cold.body.projects.action).toBe("snapshot");
  expect(cold.body.projects.headSeq).toBeGreaterThan(0);
  expect(cold.body.projects.url).toBeTruthy();
  expect(cold.body.projects.throughSeq).toBe(cold.body.projects.headSeq);
  expect(cold.body.projects.hasTail).toBeFalsy();
});
