import { randomUUID } from "node:crypto";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { sshHostsContract } from "@okouai/api-contracts/contracts/ssh-access";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { remoteDevicesRoutes } from "../remote-devices";
import { runnerSshRoutes } from "../runner-ssh";
import { sshAccessRoutes } from "../ssh-access";
import { sshConnectionsRoutes } from "../ssh-connections";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import { inlineSshKey } from "./helpers/ssh-credential";
import {
  initializeVncRuntimeTest,
  vncRunnerHeaders,
} from "./helpers/vnc-runtime";

const context = testContext();
const chat = createChatEventsFixture(context);
const hosts = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const inventory = setupApp({ context, routes: sshAccessRoutes })(
  sshHostsContract,
);
const access = setupApp({ context, routes: remoteDevicesRoutes })(
  remoteDevicesContract,
);
const runner = setupApp({ context, routes: runnerSshRoutes })(
  runnerSshContract,
);
const key = "synthetic test-only login key";
const wireKey = Object.freeze({
  algorithm: "ssh-ed25519" as const,
  fingerprint: `SHA256:${"A".repeat(43)}`,
});

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function configured() {
  initializeVncRuntimeTest();
  const runnerIdentity = {
    runnerId: randomUUID(),
    heartbeatGeneration: 5_000_000_000,
  };
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    runner: {
      runnerIdentity,
      heartbeatAuthorization: vncRunnerHeaders.authorization,
    },
  });
  owner.ownsFeatureSwitches();
  const scope = { ...owner.actor, orgId: requireOrgId(owner.actor) };
  await updateFeatureSwitchesForUser(context, scope, {
    [FeatureSwitchKey.RemoteDevices]: true,
  });

  async function launch(prompt: string) {
    const run = await owner.sendChatRun(owner.actor, { prompt });
    return {
      ...run,
      token: okouTokenFromExecution(await owner.executionInput(run.runId)),
    };
  }

  return { owner, scope, launch, runnerIdentity };
}

async function addHost(actor: ApiTestUser, host: string, username: string) {
  const result = await accept(
    hosts.create({
      headers: session(actor),
      body: {
        id: randomUUID(),
        displayName: `${username} login`,
        host,
        credential: inlineSshKey(username, key),
      },
    }),
    [201],
  );
  return result.body;
}

async function allowHost(actor: ApiTestUser, connectionId: string) {
  const device = (
    await accept(
      access.create({
        headers: session(actor),
        body: { id: randomUUID(), displayName: "My SSH device" },
      }),
      [201],
    )
  ).body;
  await accept(
    access.moveConnection({
      headers: session(actor),
      params: { deviceId: device.id, kind: "ssh", connectionId },
      body: undefined,
    }),
    [204],
  );
  await accept(
    access.setAccess({
      headers: session(actor),
      params: { deviceId: device.id },
      body: { mode: "always" },
    }),
    [200],
  );
}

async function readInventory(token: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return (
    await accept(
      inventory.list({ headers: { authorization: `Bearer ${token}` } }),
      [200],
    )
  ).body;
}

async function readIds(token: string) {
  return (await readInventory(token)).hosts
    .map((host) => {
      return host.id;
    })
    .sort();
}

test(
  "ssh-access-003 keeps a first and a replacement SSH login outside the live Chat until enabled",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { scope, launch } = await configured();
    const run = await launch("List the hosts enabled for this Chat");
    await flushWaitUntilForTest();
    context.mocks.ably.publish.mockClear();
    const first = await addHost(scope, "original.example.test", "deploy");
    await flushWaitUntilForTest();
    const notifications = context.mocks.ably.publish.mock.calls.filter(
      ([topic]) => {
        return topic === "ssh:changed" || topic === "ssh-authority-invalidated";
      },
    );
    expect(notifications).toHaveLength(2);
    expect(notifications).toContainEqual([
      "ssh:changed",
      { orgId: scope.orgId },
    ]);
    expect(notifications).toContainEqual([
      "ssh-authority-invalidated",
      { runId: run.runId, connectionId: first.id },
    ]);
    await expect(readInventory(run.token)).resolves.toStrictEqual({
      hosts: [],
      identities: [],
    });
    await accept(
      hosts.delete({
        headers: session(scope),
        params: { connectionId: first.id },
        body: { expectedGeneration: first.generation },
      }),
      [204],
    );
    await addHost(scope, "original.example.test", "deploy");
    await expect(readInventory(run.token)).resolves.toStrictEqual({
      hosts: [],
      identities: [],
    });
  },
);

test(
  "ssh-access-005 preserves two authorized login identities on the same normalized host",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { scope, launch } = await configured();
    const first = await addHost(scope, "ssh.example.com", "deploy");
    const second = await addHost(scope, "SSH.example.com.", "ubuntu");
    await allowHost(scope, first.id);
    await allowHost(scope, second.id);
    const run = await launch("List the two authorized host logins");
    const listed = await readInventory(run.token);
    expect(listed.hosts).toHaveLength(2);
    expect(listed.hosts).toStrictEqual(
      expect.arrayContaining(
        [first, second].map((login) => {
          return {
            id: login.id,
            displayName: login.displayName,
            host: "ssh.example.com",
            port: 22,
            username: login.username,
            learnedHostKey: null,
            availability: { status: "ready" },
          };
        }),
      ),
    );
    expect(JSON.stringify(listed)).not.toContain(key);
    await accept(
      hosts.delete({
        headers: session(scope),
        params: { connectionId: first.id },
        body: { expectedGeneration: first.generation },
      }),
      [204],
    );
    await expect(readIds(run.token)).resolves.toStrictEqual([second.id]);
  },
);

test(
  "ssh-access-006 resolves and pins only the allocated member's SSH login",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { scope, launch, runnerIdentity } = await configured();
    const foreign = await addHost(scope, "creator.example.com", "creator");
    await allowHost(scope, foreign.id);
    await launch("List my creator-owned machine");
    const actor = chat.bdd.user({ orgId: scope.orgId, orgRole: "org:member" });
    const member = { ...actor, orgId: scope.orgId };
    const owner = publicRunOwner(context, member, {
      afterRuns: () => {
        return deleteFeatureSwitchesForUser(context, member);
      },
    });
    await owner.run(async () => {
      await chat.bdd.completeOnboarding(member);
      await chat.api.ensurePersonalSubscriptionModel(member);
      await updateFeatureSwitchesForUser(context, member, {
        [FeatureSwitchKey.RemoteDevices]: true,
      });
    });
    const local = await addHost(member, "member.example.com", "member");
    await allowHost(member, local.id);
    const run = await owner.run(() => {
      return chat.sendChatRun(member, {
        prompt: "Open my member-owned machine",
      });
    });
    const execution = await owner.executionInput(run.runId);
    const token = okouTokenFromExecution(execution);
    await expect(readIds(token)).resolves.toStrictEqual([local.id]);
    const params = { runId: run.runId };
    const resolve = async (connectionId: string) => {
      return (
        await accept(
          runner.resolve({
            params,
            headers: vncRunnerHeaders,
            extraHeaders: { "X-Okou-Remote-Device-Policy": "1" },
            body: { connectionId, runnerIdentity },
          }),
          [200],
        )
      ).body;
    };
    const pin = async (connectionId: string, expectedGeneration: number) => {
      return (
        await accept(
          runner.pin({
            params,
            headers: vncRunnerHeaders,
            extraHeaders: { "X-Okou-Remote-Device-Policy": "1" },
            body: {
              connectionId,
              runnerIdentity,
              expectedGeneration,
              observedHostKey: wireKey,
            },
          }),
          [200],
        )
      ).body;
    };
    await expect(resolve(local.id)).resolves.toMatchObject({
      outcome: "resolved",
      host: local.host,
    });
    await expect(pin(local.id, local.generation)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: local.generation + 1,
    });
    await expect(resolve(foreign.id)).resolves.toStrictEqual({
      outcome: "unavailable",
    });
    await expect(pin(foreign.id, foreign.generation)).resolves.toStrictEqual({
      outcome: "unavailable",
    });
    await expect(readIds(token)).resolves.toStrictEqual([local.id]);
    await expect(resolve(local.id)).resolves.toMatchObject({
      outcome: "resolved",
      learnedHostKey: wireKey,
    });
    await expect(pin(local.id, local.generation)).resolves.toStrictEqual({
      outcome: "matched",
      generation: local.generation + 1,
    });
  },
);
