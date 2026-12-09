import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { sshCredentialsContract } from "@okouai/api-contracts/contracts/ssh-credentials";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { runnerSshRoutes } from "../runner-ssh";
import { sshConnectionsRoutes } from "../ssh-connections";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey, sshCredentialId } from "./helpers/ssh-credential";

const context = testContext();
const bdd = createBddApi(context);
const peerCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});
const runs = createRunsApi(context);
const hosts = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const credentials = setupApp({ context, routes: sshConnectionsRoutes })(
  sshCredentialsContract,
);
const remote = setupApp({ context, routes: chatRemoteAccessRoutes })(
  chatRemoteAccessContract,
);
const runner = setupApp({ context, routes: runnerSshRoutes })(
  runnerSshContract,
);
const key = Object.freeze({
  algorithm: "ssh-ed25519" as const,
  fingerprint: `SHA256:${Buffer.alloc(32, 1).toString("base64").slice(0, -1)}`,
});
const replacementKey = Object.freeze({
  algorithm: "ssh-ed25519" as const,
  fingerprint: `SHA256:${Buffer.alloc(32, 2).toString("base64").slice(0, -1)}`,
});
const unavailable = Object.freeze({ outcome: "unavailable" });

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function host(
  actor: ApiTestUser,
  options: {
    name?: string;
    endpoint?: string;
    credential?: Parameters<typeof hosts.create>[0]["body"]["credential"];
  } = {},
) {
  return (
    await accept(
      hosts.create({
        headers: session(actor),
        body: {
          id: randomUUID(),
          displayName: options.name ?? "Release host",
          host: options.endpoint ?? "ssh.example.com",
          port: 22,
          credential:
            options.credential ??
            inlineSshKey("deploy", "synthetic deploy key", "deploy passphrase"),
        },
      }),
      [201],
    )
  ).body;
}

type Host = Awaited<ReturnType<typeof host>>;

function enable(actor: ApiTestUser, connection: Host) {
  return accept(
    remote.updateHostDefault({
      headers: session(actor),
      params: { protocol: "ssh", connectionId: connection.id },
      body: { enabled: true },
    }),
    [200],
  );
}

async function disableRemoteDevices(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
    { [FeatureSwitchKey.RemoteDevices]: false },
  );
}

async function launch() {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  await disableRemoteDevices(actor);
  const kms = useSecretKmsProbe();
  const original = await host(actor);
  await enable(actor, original);
  const run = await owner.sendChatRun(actor, {
    prompt: "Connect to the release host",
  });
  const execution = await owner.executionInput(run.runId);
  const { runnerId, heartbeatGeneration } = runs.dispatchedRun(run.runId);
  const params = { runId: run.runId };
  const runnerHeaders = {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
  function hostBody(connection: Host) {
    return {
      connectionId: connection.id,
      runnerIdentity: { runnerId, heartbeatGeneration },
    };
  }
  return {
    actor,
    kms,
    original,
    run,
    execution,
    params,
    runnerHeaders,
    hostBody,
  };
}

type Scene = Awaited<ReturnType<typeof launch>>;

function resolve(scene: Scene, connection: Host = scene.original) {
  return accept(
    runner.resolve({
      headers: scene.runnerHeaders,
      params: scene.params,
      body: scene.hostBody(connection),
    }),
    [200],
  );
}

async function pin(
  scene: Scene,
  connection: Host,
  expectedGeneration = connection.generation,
) {
  const result = await accept(
    runner.pin({
      headers: scene.runnerHeaders,
      params: scene.params,
      body: {
        ...scene.hostBody(connection),
        expectedGeneration,
        observedHostKey: key,
      },
    }),
    [200],
  );
  return result.body;
}

async function observe(
  scene: Scene,
  connection: Host,
  at: number,
  failureReason: "authentication_failed" | null,
  expectedCreatedAt = connection.createdAt,
) {
  const result = await accept(
    runner.observe({
      headers: scene.runnerHeaders,
      params: scene.params,
      body: {
        ...scene.hostBody(connection),
        expectedGeneration: connection.generation,
        expectedCreatedAt,
        observedAt: new Date(at).toISOString(),
        failureReason,
      },
    }),
    [200],
  );
  return result.body;
}

async function list(actor: ApiTestUser) {
  return (await accept(hosts.list({ headers: session(actor) }), [200])).body
    .connections;
}

async function observations(actor: ApiTestUser) {
  return (await accept(hosts.observations({ headers: session(actor) }), [200]))
    .body.observations;
}

async function update(
  actor: ApiTestUser,
  connection: Host,
  fields: Omit<
    Parameters<typeof hosts.update>[0]["body"],
    "expectedGeneration"
  >,
) {
  return (
    await accept(
      hosts.update({
        headers: session(actor),
        params: { connectionId: connection.id },
        body: { ...fields, expectedGeneration: connection.generation },
      }),
      [200],
    )
  ).body;
}

async function reset(actor: ApiTestUser, connection: Host) {
  return (
    await accept(
      hosts.resetHostKey({
        headers: session(actor),
        params: { connectionId: connection.id },
        body: { expectedGeneration: connection.generation },
      }),
      [200],
    )
  ).body;
}

function remove(actor: ApiTestUser, connection: Host) {
  return accept(
    hosts.delete({
      headers: session(actor),
      params: { connectionId: connection.id },
      body: { expectedGeneration: connection.generation },
    }),
    [204],
  );
}

test(
  "runner-ssh-013 pins an authorized host and preserves it in the owner inventory",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    expect((await resolve(scene)).body).toMatchObject({
      outcome: "resolved",
      learnedHostKey: null,
    });
    await expect(pin(scene, scene.original)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    await expect(list(scene.actor)).resolves.toMatchObject([
      { id: scene.original.id, learnedHostKey: key },
    ]);
    const before = scene.kms.decryptCalls;
    expect((await resolve(scene)).body).toMatchObject({
      outcome: "resolved",
      learnedHostKey: key,
      generation: 2,
    });
    expect(scene.kms.decryptCalls - before).toBe(2);
  },
);

test(
  "runner-ssh-014 returns the exact host credential to the winning official Runner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const before = scene.kms.decryptCalls;
    const result = await resolve(scene);
    expect(result.body).toStrictEqual({
      outcome: "resolved",
      host: "ssh.example.com",
      port: 22,
      username: "deploy",
      generation: 1,
      learnedHostKey: null,
      privateKey: "synthetic deploy key",
      passphrase: "deploy passphrase",
    });
    expect(result.headers.get("Cache-Control")).toBe("no-store");
    expect(scene.kms.decryptCalls - before).toBe(2);
    const inventory = JSON.stringify(await list(scene.actor));
    expect(inventory).not.toContain("synthetic deploy key");
    expect(inventory).not.toContain("deploy passphrase");
  },
);

test(
  "runner-ssh-019 rereads rotated credentials and refuses a removed host",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original } = scene;
    await expect(pin(scene, original)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    const [pinned] = await list(actor);
    if (!pinned) {
      throw new Error("Expected the pinned SSH connection");
    }
    const rotated = await update(actor, pinned, {
      credential: inlineSshKey("new-user", "rotated-key"),
    });
    expect((await resolve(scene, rotated)).body).toMatchObject({
      outcome: "resolved",
      generation: 3,
      username: "new-user",
      privateKey: "rotated-key",
      passphrase: null,
      learnedHostKey: key,
    });
    await expect(pin(scene, rotated, 1)).resolves.toStrictEqual({
      outcome: "configuration_changed",
    });
    await remove(actor, rotated);
    const before = scene.kms.decryptCalls;
    expect((await resolve(scene, rotated)).body).toStrictEqual(unavailable);
    await expect(pin(scene, rotated)).resolves.toStrictEqual(unavailable);
    expect(scene.kms.decryptCalls).toBe(before);
  },
);

test(
  "runner-ssh-022 rejects obsolete observations after endpoint edits and trust resets",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original } = scene;
    const changed = await update(actor, original, { host: "new.example.com" });
    await expect(pin(scene, changed, 1)).resolves.toStrictEqual({
      outcome: "configuration_changed",
    });
    await expect(pin(scene, changed, 2)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 3,
    });
    const cleared = await reset(actor, { ...changed, generation: 3 });
    await expect(pin(scene, cleared, 2)).resolves.toStrictEqual({
      outcome: "configuration_changed",
    });
    await expect(pin(scene, cleared, 4)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 5,
    });
    await expect(pin(scene, cleared, 2)).resolves.toStrictEqual({
      outcome: "configuration_changed",
    });
    await expect(list(actor)).resolves.toMatchObject([
      {
        id: original.id,
        host: "new.example.com",
        generation: 5,
        learnedHostKey: key,
      },
    ]);
  },
);

test(
  "runner-ssh-028 revokes Runner access after the owner disables the host in the chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original, run } = scene;
    const before = await list(actor);
    const decryption = scene.kms.decryptCalls;
    const override = await accept(
      remote.setThreadOverride({
        headers: session(actor),
        params: {
          threadId: run.threadId,
          protocol: "ssh",
          connectionId: original.id,
        },
        body: { enabled: false },
      }),
      [200],
    );
    expect(override.body).toMatchObject({ enabled: false, source: "override" });
    expect((await resolve(scene)).body).toStrictEqual(unavailable);
    await expect(pin(scene, original)).resolves.toStrictEqual(unavailable);
    await expect(
      observe(scene, original, now(), "authentication_failed"),
    ).resolves.toStrictEqual(unavailable);
    expect(scene.kms.decryptCalls).toBe(decryption);
    await expect(list(actor)).resolves.toStrictEqual(before);
  },
);

test(
  "runner-ssh-007 keeps sibling credentials and trust independent on the same endpoint",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original } = scene;
    const sibling = await host(actor, {
      name: "Sibling",
      endpoint: "SSH.example.com.",
      credential: inlineSshKey("deploy", "sibling-key", "sibling-passphrase"),
    });
    await enable(actor, sibling);
    const unchanged = (await resolve(scene, sibling)).body;
    expect(unchanged).toStrictEqual({
      outcome: "resolved",
      host: "ssh.example.com",
      port: 22,
      username: "deploy",
      generation: 1,
      learnedHostKey: null,
      privateKey: "sibling-key",
      passphrase: "sibling-passphrase",
    });
    expect((await resolve(scene)).body).toMatchObject({
      privateKey: "synthetic deploy key",
    });
    await expect(
      observe(scene, original, now(), "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    await expect(
      observe(scene, sibling, now(), "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    await expect(pin(scene, original)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    await expect(observations(actor)).resolves.toMatchObject([
      { connectionId: sibling.id },
    ]);
    const rotated = await update(
      actor,
      { ...original, generation: 2 },
      { credential: inlineSshKey("rotated-login", "rotated-key") },
    );
    expect((await resolve(scene, rotated)).body).toMatchObject({
      username: "rotated-login",
      learnedHostKey: key,
      generation: 3,
    });
    expect((await resolve(scene, sibling)).body).toStrictEqual(unchanged);
    const cleared = await reset(actor, rotated);
    expect((await resolve(scene, cleared)).body).toMatchObject({
      learnedHostKey: null,
      generation: 4,
    });
    expect((await resolve(scene, sibling)).body).toStrictEqual(unchanged);
    await remove(actor, cleared);
    expect((await resolve(scene, cleared)).body).toStrictEqual(unavailable);
    expect((await resolve(scene, sibling)).body).toStrictEqual(unchanged);
    await expect(list(actor)).resolves.toMatchObject([{ id: sibling.id }]);
  },
);

test(
  "runner-ssh-009 (1/2) records current host observations and preserves credentials",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original } = scene;
    const stable = await list(actor);
    const response = await resolve(scene);
    const createdAt = response.headers.get("X-SSH-Connection-Created-At");
    expect(createdAt).toBe(original.createdAt);
    const differentDigit = (Number(original.createdAt.at(-2)) + 1) % 10;
    const otherInstance =
      original.createdAt.slice(0, -2) + differentDigit + "Z";
    const time = now();
    const startDecryption = scene.kms.decryptCalls;
    context.mocks.ably.publish.mockClear();
    const ignored = await observe(
      scene,
      original,
      time - 1000,
      "authentication_failed",
      otherInstance,
    );
    expect(ignored).toStrictEqual({ outcome: "ignored" });
    await expect(observations(actor)).resolves.toStrictEqual([]);
    await expect(
      observe(scene, original, time - 1000, "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    await expect(observations(actor)).resolves.toMatchObject([
      {
        connectionId: original.id,
        generation: 1,
        failureReason: "authentication_failed",
      },
    ]);
    await flushWaitUntilForTest();
    expect(
      context.mocks.ably.publish.mock.calls.map(([topic]) => {
        return topic;
      }),
    ).toStrictEqual(["ssh:changed"]);
    await expect(observe(scene, original, time, null)).resolves.toStrictEqual({
      outcome: "recorded",
    });
    await expect(observations(actor)).resolves.toMatchObject([
      { connectionId: original.id, failureReason: null },
    ]);
    await expect(
      observe(scene, original, time - 1000, "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    await expect(observe(scene, original, time, null)).resolves.toStrictEqual({
      outcome: "ignored",
    });
    await expect(
      observe(scene, original, time + 120_000, "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    const later = now();
    await expect(observe(scene, original, later, null)).resolves.toStrictEqual({
      outcome: "recorded",
    });
    await expect(observations(actor)).resolves.toMatchObject([
      { connectionId: original.id, observedAt: new Date(later).toISOString() },
    ]);
    await expect(list(actor)).resolves.toStrictEqual(stable);
    expect(scene.kms.decryptCalls).toBe(startDecryption);
  },
);

test(
  "runner-ssh-009 (2/2) keeps an observation visible only to its owning user",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const event = await observe(
      scene,
      scene.original,
      now(),
      "authentication_failed",
    );
    expect(event).toStrictEqual({ outcome: "recorded" });
    await expect(observations(scene.actor)).resolves.toMatchObject([
      {
        connectionId: scene.original.id,
        failureReason: "authentication_failed",
      },
    ]);
    const peer = bdd.user();
    const execution = await peerCredentials.forActor(peer);
    await host(peer, { name: "Other owner's host" });
    const peerQueue = await runs.readRunQueue(peer);
    expect(
      peerQueue.body.runningTasks.some((task) => {
        return task.runId === execution.runId;
      }),
    ).toBeTruthy();
    await expect(observations(peer)).resolves.toStrictEqual([]);
  },
);

test(
  "runner-ssh-005 rotates every referencing host and rebinds only the selected connection",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await launch();
    const { actor, original } = scene;
    const credentialId = sshCredentialId(original);
    const shared = await host(actor, {
      name: "Shared host",
      credential: { id: credentialId },
    });
    const unrelated = await host(actor, {
      name: "Other login",
      credential: inlineSshKey("other", "other-key"),
    });
    await enable(actor, shared);
    await enable(actor, unrelated);
    await expect(pin(scene, original)).resolves.toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    const params = { credentialId };
    const initialGenerations = (await list(actor)).map(({ id, generation }) => {
      return { id, generation };
    });
    context.mocks.ably.publish.mockClear();
    const renamed = await accept(
      credentials.update({
        headers: session(actor),
        params,
        body: { name: "Renamed login", expectedRevision: 1 },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(
      context.mocks.ably.publish.mock.calls.map(([topic]) => {
        return topic;
      }),
    ).toStrictEqual(["ssh:changed"]);
    expect(
      (await list(actor)).map(({ id, generation }) => {
        return { id, generation };
      }),
    ).toStrictEqual(initialGenerations);
    context.mocks.ably.publish.mockClear();
    const rotated = await accept(
      credentials.update({
        headers: session(actor),
        params,
        body: {
          expectedRevision: renamed.body.revision,
          username: "operator",
          authentication: {
            method: "password",
            password: "synthetic rotated password",
          },
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(context.mocks.ably.publish.mock.calls).toContainEqual([
      "ssh-authority-invalidated",
      { runId: scene.run.runId, connectionId: null },
    ]);
    expect(context.mocks.ably.publish.mock.calls).toContainEqual([
      "ssh:changed",
      { orgId: actor.orgId },
    ]);
    const primary = await resolve(scene);
    const second = await resolve(scene, shared);
    expect(primary.body).toMatchObject({
      outcome: "resolved_password",
      generation: 3,
      username: "operator",
      password: "synthetic rotated password",
      learnedHostKey: key,
    });
    expect(second.body).toMatchObject({
      outcome: "resolved_password",
      generation: 2,
      username: "operator",
      password: "synthetic rotated password",
      learnedHostKey: null,
    });
    expect(primary.body).not.toHaveProperty("privateKey");
    expect(second.body).not.toHaveProperty("privateKey");
    expect((await resolve(scene, unrelated)).body).toMatchObject({
      username: "other",
      privateKey: "other-key",
      generation: 1,
    });
    await expect(pin(scene, shared, 1)).resolves.toStrictEqual({
      outcome: "configuration_changed",
    });
    await expect(
      observe(scene, shared, now(), "authentication_failed"),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    const rebound = await update(
      actor,
      { ...shared, generation: 2 },
      { credential: { id: sshCredentialId(unrelated) } },
    );
    expect((await resolve(scene, rebound)).body).toMatchObject({
      username: "other",
      privateKey: "other-key",
      generation: 3,
    });
    expect((await resolve(scene)).body).toStrictEqual(primary.body);
    await accept(
      credentials.update({
        headers: session(actor),
        params,
        body: {
          expectedRevision: rotated.body.revision,
          authentication: {
            method: "private_key",
            privateKey: "new-key",
            passphrase: null,
          },
        },
      }),
      [200],
    );
    const latest = await resolve(scene);
    expect(latest.body).toMatchObject({
      outcome: "resolved",
      privateKey: "new-key",
      username: "operator",
      passphrase: null,
      learnedHostKey: key,
    });
    expect(latest.body).not.toHaveProperty("password");
    expect((await resolve(scene, rebound)).body).toMatchObject({
      username: "other",
      privateKey: "other-key",
      generation: 3,
    });
  },
);

test(
  "ssh-connections-005 keeps SSH inventory and Runner credentials coherent through edits, trust resets and deletion",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    await disableRemoteDevices(actor);
    const id = randomUUID();
    const privateKey = "  synthetic release key\n";
    const passphrase = " synthetic release passphrase ";
    useSecretKmsProbe();
    const headers = session(actor);
    const params = { connectionId: id };
    const created = await accept(
      hosts.create({
        headers,
        body: {
          id,
          displayName: "  Production  ",
          host: "  BÜCHER.Example.  ",
          credential: inlineSshKey("  deploy  ", privateKey, passphrase),
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      id,
      displayName: "Production",
      host: "xn--bcher-kva.example",
      port: 22,
      username: "deploy",
      generation: 1,
      learnedHostKey: null,
    });
    expect(JSON.stringify(created.body)).not.toMatch(
      /privateKey|passphrase|vm0secret:/u,
    );
    const [summary, list] = await Promise.all([
      accept(hosts.summary({ headers }), [200]),
      accept(hosts.list({ headers }), [200]),
    ]);
    expect(summary.body).toStrictEqual({ configuredCount: 1 });
    expect(list.body.connections).toStrictEqual([created.body]);
    await accept(
      remote.updateHostDefault({
        headers,
        params: { protocol: "ssh", ...params },
        body: { enabled: true },
      }),
      [200],
    );

    const run = await owner.sendChatRun(actor, {
      prompt: "Read my configured release host",
    });
    await owner.executionInput(run.runId);
    const { runnerId, heartbeatGeneration } = createRunsApi(
      context,
    ).dispatchedRun(run.runId);
    const onRun = {
      headers: {
        authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
      },
      params: { runId: run.runId },
    };
    const runnerHost = {
      connectionId: id,
      runnerIdentity: { runnerId, heartbeatGeneration },
    };
    const resolve = () => {
      return accept(runner.resolve({ ...onRun, body: runnerHost }), [200]);
    };
    const pin = (expectedGeneration: number, observedHostKey: typeof key) => {
      return accept(
        runner.pin({
          ...onRun,
          body: { ...runnerHost, expectedGeneration, observedHostKey },
        }),
        [200],
      );
    };
    const update = (body: Parameters<typeof hosts.update>[0]["body"]) => {
      return accept(hosts.update({ headers, params, body }), [200]);
    };
    const reset = (expectedGeneration: number) => {
      return accept(
        hosts.resetHostKey({ headers, params, body: { expectedGeneration } }),
        [200],
      );
    };

    expect((await resolve()).body).toMatchObject({
      outcome: "resolved",
      privateKey,
      passphrase,
    });
    expect((await pin(1, key)).body).toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    expect(
      (
        await update({
          expectedGeneration: 2,
          displayName: "Renamed",
          credential: inlineSshKey("operator", privateKey, passphrase),
        })
      ).body,
    ).toMatchObject({
      generation: 3,
      username: "operator",
      displayName: "Renamed",
      learnedHostKey: key,
    });
    expect(
      (
        await update({
          expectedGeneration: 3,
          credential: inlineSshKey("operator", "replacement\n"),
        })
      ).body,
    ).toMatchObject({ generation: 4, learnedHostKey: key });
    expect((await resolve()).body).toMatchObject({
      outcome: "resolved",
      privateKey: "replacement\n",
      passphrase: null,
    });
    expect(
      (
        await update({
          expectedGeneration: 4,
          host: "2001:0DB8:0:0::1",
          port: 2222,
        })
      ).body,
    ).toMatchObject({
      generation: 5,
      host: "2001:db8::1",
      port: 2222,
      learnedHostKey: null,
    });
    expect((await pin(5, replacementKey)).body).toStrictEqual({
      outcome: "pinned",
      generation: 6,
    });
    expect((await reset(6)).body).toMatchObject({
      generation: 7,
      learnedHostKey: null,
    });
    expect((await reset(7)).body).toMatchObject({
      generation: 8,
      learnedHostKey: null,
    });

    const [staleUpdate, staleReset] = await Promise.all([
      accept(
        hosts.update({
          headers,
          params,
          body: { expectedGeneration: 7, displayName: "Stale" },
        }),
        [409],
      ),
      accept(
        hosts.resetHostKey({
          headers,
          params,
          body: { expectedGeneration: 7 },
        }),
        [409],
      ),
    ]);
    expect(staleUpdate.body.error.message).toContain("modified");
    expect(staleReset.body.error.message).toContain("modified");
    await accept(
      hosts.delete({ headers, params, body: { expectedGeneration: 8 } }),
      [204],
    );
    const remaining = await accept(hosts.summary({ headers }), [200]);
    expect(remaining.body).toStrictEqual({ configuredCount: 0 });
  },
);
