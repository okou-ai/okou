import { createPublicComputerUseScenario } from "./helpers/public-computer-use-scenario";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { randomUUID } from "node:crypto";
import { afterEach, describe, expect, it } from "vitest";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import {
  createDeferredPromise,
  joinAll,
  settleIncludingAbort,
} from "../../utils";
import { phoneUseContract as contract } from "@okouai/api-contracts/contracts/phone-use";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { phoneUseRoutes } from "../phone-use";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitchesRoutes } from "../feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesRoutes } from "../remote-devices";

const context = testContext();
afterEach(clearMockNow);
const staffOrg = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
const headers = Object.freeze({ authorization: "Bearer native-session" });
function authenticate(
  userId = `user_${randomUUID()}`,
  orgId = staffOrg,
  sessionId = `sess_${randomUUID()}`,
) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, sessionId, orgRole: "org:admin" };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId,
    status: "active",
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [
        {
          organization: { id: orgId },
          publicUserData: { userId },
          role: "org:admin",
        },
      ],
      totalCount: 1,
    },
  );
  return { userId, orgId, sessionId };
}
const body = Object.freeze({
  installationId: randomUUID(),
  displayName: "Owner iPhone",
  osVersion: "27.1",
  appVersion: "1" as const,
  protocolVersion: 1 as const,
});
function api() {
  return setupApp({ context, routes: phoneUseRoutes })(contract);
}
function featureApi() {
  return setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
}
function setPhoneUse(enabled: boolean) {
  return accept(
    featureApi().update({
      headers,
      body: { switches: { [FeatureSwitchKey.PhoneUse]: enabled } },
    }),
    [200],
  );
}

test("guides a Run without Phone Use write capability after Remote Devices is enabled", async () => {
  const scenario = createPublicComputerUseScenario(context);
  const orgId = `org_${randomUUID()}`;
  const actor = scenario.user({ orgId });
  await scenario.prepareActor(actor);
  authenticate(actor.userId, orgId);
  await setPhoneUse(true);

  const run = await scenario.launchRun(actor);
  await scenario.run(async () => {
    authenticate(actor.userId, orgId);
    const client = api();
    const request = {
      headers: { authorization: `Bearer ${run.token}` },
      body: { id: randomUUID(), action: { kind: "observe" as const } },
    };
    const legacy = await accept(client.create(request), [403]);
    expect(legacy.body.error.message).toContain("Connectors menu");

    await accept(
      featureApi().update({
        headers,
        body: { switches: { [FeatureSwitchKey.RemoteDevices]: true } },
      }),
      [200],
    );
    const deviceMode = await accept(client.create(request), [403]);
    expect(deviceMode.body.error.message).toBe(
      "Start a new Run to use Phone Use with Remote Devices.",
    );
  });
});

test(
  "admits the current Run after device approval and checks the policy again at native claim",
  { timeout: 30_000 },
  async () => {
    const scenario = createPublicComputerUseScenario(context);
    const actor = scenario.user({ orgId: `org_${randomUUID()}` });
    await scenario.prepareActor(actor);
    if (!actor.orgId) {
      throw new Error("Expected organization context");
    }
    const orgId = actor.orgId;
    const sessionId = `sess_${randomUUID()}`;
    const client = api();
    const policy = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    authenticate(actor.userId, orgId, sessionId);
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "phone.key",
      timestamp: now(),
      nonce: "nonce",
      mac: "mac",
      capability: "{}",
      clientId: actor.userId,
    });
    await accept(
      featureApi().update({
        headers,
        body: {
          switches: {
            [FeatureSwitchKey.PhoneUse]: true,
            [FeatureSwitchKey.RemoteDevices]: true,
          },
        },
      }),
      [200],
    );
    const registered = await accept(client.register({ headers, body }), [200]);
    const params = { deviceId: registered.body.id };
    const generation = registered.body.generation;
    await accept(
      client.heartbeat({ headers, params, body: { generation, ready: true } }),
      [200],
    );
    const [device] = (await accept(policy.list({ headers }), [200])).body
      .devices;
    if (!device) {
      throw new Error("Expected the registered phone's Remote Device");
    }

    const chat = createChatFilesBddApi(context);
    const otherThread = await scenario.run(() => {
      return chat.createThread(actor, {});
    });
    const run = await scenario.launchRun(actor);
    const execution = await scenario.executionInput(actor, run.runId);
    expect(execution.appendSystemPrompt).toContain(
      "Pass the iOS connection ID to each Phone Use action",
    );
    expect(execution.appendSystemPrompt).not.toContain(
      "No phone is authorized for this Run",
    );
    expect(execution.appendSystemPrompt).not.toContain(
      "a host `request-access` request declaring every `--require-permission`",
    );
    authenticate(actor.userId, orgId, sessionId);
    const agentHeaders = { authorization: `Bearer ${run.token}` };
    const request = {
      headers: agentHeaders,
      body: {
        id: randomUUID(),
        ...params,
        action: { kind: "observe" as const },
      },
    };
    await accept(client.create(request), [403]);
    await accept(
      client.grant({
        headers,
        body: { ...params, generation, threadId: run.threadId, allow: true },
      }),
      [403],
    );
    await accept(
      policy.approve({
        headers,
        params: { threadId: run.threadId },
        body: { deviceId: device.id },
      }),
      [200],
    );
    expect((await accept(client.create(request), [200])).body.status).toBe(
      "queued",
    );
    const nativeNext = { headers, params, body: { generation } };
    expect(
      (
        await accept(
          client.next({
            ...nativeNext,
            body: { generation, threadId: otherThread.id },
          }),
          [200],
        )
      ).body.operation,
    ).toBeNull();
    const claimed = await accept(
      client.next({
        ...nativeNext,
        body: { generation, threadId: run.threadId },
      }),
      [200],
    );
    expect(claimed.body.operation?.id).toBe(request.body.id);
    const mismatchedSession = await accept(
      client.next({
        ...nativeNext,
        body: {
          generation,
          threadId: otherThread.id,
          activeRunId: run.runId,
          activeGrantId: claimed.body.operation?.grantId,
        },
      }),
      [200],
    );
    expect(mismatchedSession.body).toMatchObject({
      operation: null,
      sessionEnded: true,
    });
    await accept(
      policy.setAccess({
        headers,
        params: { deviceId: device.id },
        body: { mode: "denied" },
      }),
      [200],
    );
    await accept(
      client.complete({
        ...nativeNext,
        body: {
          generation,
          operationId: request.body.id,
          result: { status: "succeeded" },
        },
      }),
      [200],
    );
    await accept(
      client.create({
        ...request,
        body: { ...request.body, id: randomUUID() },
      }),
      [403],
    );
    await accept(
      policy.approve({
        headers,
        params: { threadId: run.threadId },
        body: { deviceId: device.id },
      }),
      [200],
    );
    await accept(
      client.create({
        ...request,
        body: { ...request.body, id: randomUUID() },
      }),
      [200],
    );
    await accept(
      policy.setAccess({
        headers,
        params: { deviceId: device.id },
        body: { mode: "denied" },
      }),
      [200],
    );
    expect(
      (await accept(client.next(nativeNext), [200])).body.operation,
    ).toBeNull();
  },
);

test(
  "an iOS poll scoped to its previous Chat grant cannot claim device-policy work",
  { timeout: 30_000 },
  async () => {
    const scenario = createPublicComputerUseScenario(context);
    const orgId = `org_${randomUUID()}`;
    const actor = scenario.user({ orgId });
    await scenario.prepareActor(actor);
    const chat = createChatFilesBddApi(context);
    const thread = await scenario.run(() => {
      return chat.createThread(actor, {});
    });
    const sessionId = `sess_${randomUUID()}`;
    authenticate(actor.userId, orgId, sessionId);
    await setPhoneUse(true);
    const client = api();
    const registered = await accept(client.register({ headers, body }), [200]);
    const { id: deviceId, generation } = registered.body;
    const params = { deviceId };
    await accept(
      client.heartbeat({ headers, params, body: { generation, ready: true } }),
      [200],
    );
    await accept(
      client.grant({
        headers,
        body: { deviceId, generation, threadId: thread.id, allow: true },
      }),
      [200],
    );

    const run = await scenario.launchRun(actor, undefined, thread.id);
    authenticate(actor.userId, orgId, sessionId);
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "phone.key",
      timestamp: now(),
      nonce: "nonce",
      mac: "mac",
      capability: "{}",
      clientId: actor.userId,
    });
    const agentHeaders = { authorization: `Bearer ${run.token}` };
    const action = { kind: "observe" as const };
    const legacy = await accept(
      client.create({
        headers: agentHeaders,
        body: { id: randomUUID(), action },
      }),
      [200],
    );
    const native = {
      headers,
      params,
      body: { generation, threadId: thread.id },
    };
    const first = await accept(client.next(native), [200]);
    expect(first.body.operation?.id).toBe(legacy.body.id);
    await accept(
      client.complete({
        headers,
        params,
        body: {
          generation,
          operationId: legacy.body.id,
          result: { status: "succeeded" },
        },
      }),
      [200],
    );

    await accept(
      featureApi().update({
        headers,
        body: { switches: { [FeatureSwitchKey.RemoteDevices]: true } },
      }),
      [200],
    );
    const policy = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const [device] = (await accept(policy.list({ headers }), [200])).body
      .devices;
    if (!device) {
      throw new Error("Expected the registered phone's Remote Device");
    }
    await accept(
      policy.approve({
        headers,
        params: { threadId: thread.id },
        body: { deviceId: device.id },
      }),
      [200],
    );
    const current = await accept(
      client.create({
        headers: agentHeaders,
        body: { id: randomUUID(), deviceId, action },
      }),
      [200],
    );
    expect(current.body.grantId).not.toBe(legacy.body.grantId);
    const poll = { ...native.body, activeRunId: run.runId };
    const stale = await accept(
      client.next({
        ...native,
        body: { ...poll, activeGrantId: legacy.body.grantId },
      }),
      [200],
    );
    expect(stale.body.operation).toBeNull();
    const claimed = await accept(
      client.next({
        ...native,
        body: { ...poll, activeGrantId: current.body.grantId },
      }),
      [200],
    );
    expect(claimed.body.operation?.id).toBe(current.body.id);
  },
);

describe("Phone Use native connection authority", () => {
  it("returns temporary unavailability without making the device ready when Clerk times out", async () => {
    const actor = authenticate();
    await setPhoneUse(true);
    const client = api();
    const registered = await accept(client.register({ headers, body }), [200]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId }],
    });
    const release = createDeferredPromise<void>(context.signal);
    context.mocks.clerk.sessions.getSession.mockImplementationOnce(async () => {
      await release.promise;
      return { id: actor.sessionId, userId: actor.userId, status: "active" };
    });

    const response = await accept(
      client
        .heartbeat({
          headers,
          params: { deviceId: registered.body.id },
          body: { generation: registered.body.generation, ready: true },
        })
        .finally(() => {
          release.resolve();
        }),
      [503],
    );
    expect(response.body.error.code).toBe("PROVIDER_UNAVAILABLE");
    const listed = await accept(client.devices({ headers }), [200]);
    expect(listed.body.devices).toStrictEqual([
      expect.objectContaining({ id: registered.body.id, online: false }),
    ]);
  });
  it("advertises online only while native control and presence are available and fences replaced connections", async () => {
    const actor = authenticate();
    await setPhoneUse(true);
    const client = api();
    const registered = await accept(client.register({ headers, body }), [200]);
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "test.key",
      nonce: "nonce",
      mac: "mac",
      timestamp: now(),
      clientId: actor.userId,
      ttl: 300_000,
      capability: "{}",
    });
    const realtime = await accept(
      client.realtime({
        headers,
        params: { deviceId: registered.body.id },
        body: { generation: registered.body.generation },
      }),
      [200],
    );
    const present = new Set([realtime.body.channel]);
    context.mocks.ably.presenceGet.mockImplementation((channel: unknown) => {
      return Promise.resolve({
        items:
          typeof channel === "string" && present.has(channel)
            ? [{ clientId: actor.userId }]
            : [],
      });
    });
    mockNow(now() + 120_000);
    const connected = await accept(client.devices({ headers }), [200]);
    expect(connected.body.devices).toStrictEqual([
      expect.objectContaining({
        id: registered.body.id,
        online: false,
      }),
    ]);
    await accept(
      client.heartbeat({
        headers,
        params: { deviceId: registered.body.id },
        body: { generation: registered.body.generation, ready: true },
      }),
      [200],
    );
    const enabled = await accept(client.devices({ headers }), [200]);
    expect(enabled.body.devices).toStrictEqual([
      expect.objectContaining({
        id: registered.body.id,
        online: true,
      }),
    ]);
    mockNow(now() + 45_001);
    const expired = await accept(client.devices({ headers }), [200]);
    expect(expired.body.devices).toStrictEqual([
      expect.objectContaining({ online: false }),
    ]);
    await accept(
      client.heartbeat({
        headers,
        params: { deviceId: registered.body.id },
        body: { generation: registered.body.generation, ready: true },
      }),
      [200],
    );
    present.clear();
    const disconnected = await accept(client.devices({ headers }), [200]);
    expect(disconnected.body.devices).toStrictEqual([
      expect.objectContaining({
        id: registered.body.id,
        online: false,
      }),
    ]);
    present.add(realtime.body.channel);
    await accept(client.register({ headers, body }), [200]);
    const replaced = await accept(client.devices({ headers }), [200]);
    expect(replaced.body.devices).toStrictEqual([
      expect.objectContaining({
        id: registered.body.id,
        generation: registered.body.generation + 1,
        online: false,
      }),
    ]);
  });
  it("reports presence lookup failures without pretending all phones are offline", async () => {
    authenticate();
    await setPhoneUse(true);
    const client = api();
    await accept(client.register({ headers, body }), [200]);
    context.mocks.ably.presenceGet.mockRejectedValue(
      new Error("Presence unavailable"),
    );
    const unavailable = await accept(client.devices({ headers }), [503]);
    expect(unavailable.body.error.code).toBe("PROVIDER_UNAVAILABLE");
    context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
    const recovered = await accept(client.devices({ headers }), [200]);
    expect(recovered.body.devices).toStrictEqual([
      expect.objectContaining({ online: false }),
    ]);
  });
  it("replaces a connection without allowing its previous generation to go online", async () => {
    authenticate();
    await setPhoneUse(true);
    const client = api();
    const first = await accept(client.register({ headers, body }), [200]);
    await accept(
      client.heartbeat({
        headers,
        params: { deviceId: first.body.id },
        body: { generation: first.body.generation, ready: true },
      }),
      [200],
    );
    const second = await accept(client.register({ headers, body }), [200]);
    expect(second.body).toMatchObject({
      id: first.body.id,
      generation: first.body.generation + 1,
      online: false,
    });
    await accept(
      client.heartbeat({
        headers,
        params: { deviceId: first.body.id },
        body: { generation: first.body.generation, ready: true },
      }),
      [409],
    );
    const listed = await accept(client.devices({ headers }), [200]);
    expect(listed.body.devices).toStrictEqual([
      expect.objectContaining({ id: first.body.id, online: false }),
    ]);
  });
  it("fences a delayed disconnect after a replacement connection goes online", async () => {
    const actor = authenticate();
    await setPhoneUse(true);
    const client = api();
    const first = await accept(client.register({ headers, body }), [200]);
    const entered = createDeferredPromise<void>(context.signal),
      release = createDeferredPromise<void>(context.signal);
    context.mocks.clerk.sessions.getSession.mockImplementationOnce(async () => {
      entered.resolve();
      await release.promise;
      return { id: actor.sessionId, userId: actor.userId, status: "active" };
    });
    const pending = client.disconnect({
      headers,
      params: { deviceId: first.body.id },
      body: { generation: first.body.generation },
    });
    await entered.promise;
    const replacement = await settleIncludingAbort(async () => {
      const registered = await accept(
        client.register({ headers, body }),
        [200],
      );
      await accept(
        client.heartbeat({
          headers,
          params: { deviceId: registered.body.id },
          body: { generation: registered.body.generation, ready: true },
        }),
        [200],
      );
      return registered.body;
    });
    release.resolve();
    const disconnected = await settleIncludingAbort(pending);
    if (!replacement.ok) {
      throw replacement.error;
    }
    if (!disconnected.ok) {
      throw disconnected.error;
    }
    expect(disconnected.value.status).toBe(409);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId }],
    });
    const listed = await accept(client.devices({ headers }), [200]);
    expect(listed.body.devices).toStrictEqual([
      expect.objectContaining({
        id: first.body.id,
        generation: replacement.value.generation,
        online: true,
      }),
    ]);
  });
  it("keeps device ownership private and prevents another account from disconnecting it", async () => {
    authenticate();
    await setPhoneUse(true);
    const client = api();
    const registered = await accept(client.register({ headers, body }), [200]);
    authenticate();
    await setPhoneUse(true);
    const other = await accept(client.devices({ headers }), [200]);
    expect(other.body.devices).toStrictEqual([]);
    await accept(
      client.disconnect({
        headers,
        params: { deviceId: registered.body.id },
        body: { generation: registered.body.generation },
      }),
      [409],
    );
  });
  it.each([
    { name: "a staff organization", orgId: staffOrg },
    { name: "another organization", orgId: `org_${randomUUID()}` },
  ])(
    "requires explicit opt-in and a live native session in $name",
    async ({ orgId }) => {
      authenticate(undefined, orgId);
      const initial = await accept(featureApi().get({ headers }), [200]);
      expect(
        initial.body.effectiveSwitches[FeatureSwitchKey.PhoneUse],
      ).toBeFalsy();
      const disabled = await accept(api().register({ headers, body }), [403]);
      expect(disabled.body.error.message).toContain("disabled");

      const enabled = await setPhoneUse(true);
      expect(
        enabled.body.effectiveSwitches[FeatureSwitchKey.PhoneUse],
      ).toBeTruthy();
      const registered = await accept(api().register({ headers, body }), [200]);

      await setPhoneUse(false);
      await accept(api().devices({ headers }), [403]);
      // Turning the feature off must still let the owner retire the connection.
      await accept(
        api().disconnect({
          headers,
          params: { deviceId: registered.body.id },
          body: { generation: registered.body.generation },
        }),
        [200],
      );

      await setPhoneUse(true);
      context.mocks.clerk.sessions.getSession.mockResolvedValue({
        id: "retired",
        userId: "another-user",
        status: "revoked",
      });
      await accept(api().register({ headers, body }), [403]);
    },
  );
});

test("chat consent stays owner-scoped and can be revoked without native readiness", async () => {
  const scenario = createPublicComputerUseScenario(context);
  const orgId = `org_${randomUUID()}`;
  const actor = scenario.user({ orgId });
  await scenario.prepareActor(actor);
  const chat = createChatFilesBddApi(context);
  const thread = await scenario.run(() => {
    return chat.createThread(actor, {});
  });
  const nativeSession = `sess_native_${randomUUID()}`;
  const client = api();
  const registered = await scenario.run(async () => {
    authenticate(actor.userId, orgId, nativeSession);
    await setPhoneUse(true);
    return accept(client.register({ headers, body }), [200]);
  });
  const selection = {
    deviceId: registered.body.id,
    generation: registered.body.generation,
  };
  await scenario.run(async () => {
    authenticate(actor.userId, orgId, `sess_web_${randomUUID()}`);
    context.mocks.clerk.sessions.getSession.mockResolvedValue({
      id: nativeSession,
      userId: actor.userId,
      status: "active",
    });
    await accept(
      client.grant({
        headers,
        body: {
          ...selection,
          generation: selection.generation + 1,
          threadId: thread.id,
          allow: true,
        },
      }),
      [404],
    );
    await accept(
      client.grant({
        headers,
        body: { ...selection, threadId: thread.id, allow: true },
      }),
      [200],
    );
    const current = await accept(
      client.chatGrant({ headers, params: { threadId: thread.id } }),
      [200],
    );
    expect(current.body.selection).toStrictEqual(selection);
  });
  await scenario.run(async () => {
    authenticate(undefined, orgId);
    await setPhoneUse(true);
    await accept(
      client.chatGrant({ headers, params: { threadId: thread.id } }),
      [404],
    );
    await accept(
      client.grant({
        headers,
        body: { ...selection, threadId: thread.id, allow: true },
      }),
      [404],
    );
  });
  await scenario.run(async () => {
    authenticate(actor.userId, orgId, `sess_web_${randomUUID()}`);
    context.mocks.clerk.sessions.getSession.mockResolvedValue({
      id: nativeSession,
      userId: actor.userId,
      status: "revoked",
    });
    await accept(
      client.grant({
        headers,
        body: { ...selection, threadId: thread.id, allow: true },
      }),
      [403],
    );
    await setPhoneUse(false);
    await accept(
      client.grant({
        headers,
        body: { ...selection, threadId: thread.id, allow: false },
      }),
      [200],
    );
    const revoked = await accept(
      client.chatGrant({ headers, params: { threadId: thread.id } }),
      [200],
    );
    expect(revoked.body.selection).toBeNull();
  });
});

test(
  "binds real Run tokens to a replaceable chat grant and validates every native commit",
  { timeout: 30_000 },
  async () => {
    // Future-clock Runner registrations prune the fleet across groups.
    await setupApp({ context, routes: phoneUseRoutes, isolatePg: true });
    const orgId = `org_${randomUUID()}`;
    const scenario = createPublicComputerUseScenario(context);
    const actor = scenario.user({ orgId });
    await scenario.prepareActor(actor);
    const chat = createChatFilesBddApi(context);
    const thread = await scenario.run(() => {
      return chat.createThread(actor, {
        title: "Phone task",
      });
    });
    const sessionId = `sess_${randomUUID()}`;
    const client = api();
    const device = await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await setPhoneUse(true);
      return accept(client.register({ headers, body }), [200]);
    });
    const params = { deviceId: device.body.id };
    const generation = device.body.generation;
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, `sess_web_${randomUUID()}`);
      context.mocks.clerk.sessions.getSession.mockResolvedValue({
        id: sessionId,
        userId: actor.userId,
        status: "active",
      });
      await accept(
        client.grant({
          headers,
          body: { ...params, generation, threadId: thread.id, allow: true },
        }),
        [200],
      );
      const selection = await accept(
        client.chatGrant({ headers, params: { threadId: thread.id } }),
        [200],
      );
      expect(selection.body.selection).toStrictEqual({
        deviceId: device.body.id,
        generation,
      });
      // Browser consent must not become device lifecycle authority.
      await accept(
        client.heartbeat({
          headers,
          params,
          body: { generation, ready: true },
        }),
        [409],
      );
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.heartbeat({
          headers,
          params,
          body: { generation, ready: true },
        }),
        [200],
      );
    });
    const run = await scenario.launchRun(actor, undefined, thread.id);
    const execution = await scenario.executionInput(actor, run.runId);
    expect(execution.appendSystemPrompt).toContain(
      "This Run captured a Phone Use grant",
    );
    expect(execution.appendSystemPrompt).toContain(
      "a host `request-access` request declaring every `--require-permission`",
    );
    const agentHeaders = { authorization: `Bearer ${run.token}` };
    await scenario.run(async () => {
      // Retrying the same owner selection preserves the Run's captured grant.
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.grant({
          headers,
          body: { ...params, generation, threadId: thread.id, allow: true },
        }),
        [200],
      );
      await accept(
        client.grant({
          headers: agentHeaders,
          body: { ...params, generation, threadId: thread.id, allow: true },
        }),
        [403],
      );
    });
    context.mocks.ably.createTokenRequest.mockImplementation((options) => {
      const params = options as {
        capability: Record<string, string[]>;
        clientId: string;
      };
      return Promise.resolve({
        keyName: "phone.key",
        timestamp: 1,
        nonce: "nonce",
        mac: "mac",
        capability: JSON.stringify(params.capability),
        clientId: params.clientId,
      });
    });
    const id = randomUUID();
    const action = {
      kind: "tap" as const,
      app: "com.example.notes",
      snapshotId: randomUUID(),
      elementId: "0",
      confirmation: "Send the reviewed message",
    };
    const mismatch = await scenario.run(() => {
      return accept(
        client.create({
          headers: agentHeaders,
          body: { id, deviceId: randomUUID(), action },
        }),
        [403],
      );
    });
    expect(mismatch.body.error.message).toContain(
      "does not match the phone authorized for this Run",
    );
    const submitted = await scenario.run(() => {
      return accept(
        client.create({ headers: agentHeaders, body: { id, action } }),
        [200],
      );
    });
    expect(submitted.body).toMatchObject({
      id,
      runId: run.runId,
      deviceId: device.body.id,
      status: "queued",
    });
    expect(submitted.body.realtime).toMatchObject({
      channelName: `phone-use-result:${orgId}:${actor.userId}:${id}`,
      eventName: "resultChanged",
      tokenRequest: {
        capability: JSON.stringify({
          [`phone-use-result:${orgId}:${actor.userId}:${id}`]: ["subscribe"],
        }),
      },
    });
    const subscription = await scenario.run(() => {
      return accept(
        client.get({
          headers: agentHeaders,
          params: { operationId: id },
          query: { realtime: "true" },
        }),
        [200],
      );
    });
    expect(subscription.body.realtime?.channelName).toBe(
      submitted.body.realtime?.channelName,
    );
    // A lost wakeup must not make retrying the same command identity fail.
    context.mocks.ably.publish.mockRejectedValueOnce(
      new Error("Notification unavailable"),
    );
    const duplicate = await scenario.run(() => {
      return accept(
        client.create({
          headers: agentHeaders,
          body: { id, deviceId: device.body.id.toUpperCase(), action },
        }),
        [200],
      );
    });
    expect(duplicate.body).toMatchObject({ id, deviceId: device.body.id });
    await scenario.run(() => {
      return accept(
        client.create({
          headers: agentHeaders,
          body: { id, action: { kind: "session.stop" } },
        }),
        [409],
      );
    });
    const claimed = await scenario.run(() => {
      authenticate(actor.userId, orgId, sessionId);
      return accept(
        client.next({
          headers,
          params,
          body: { generation },
        }),
        [200],
      );
    });
    expect(claimed.body.operation).toMatchObject({ id, status: "running" });
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.validate({
          headers,
          params,
          body: { generation, operationId: id },
        }),
        [200],
      );
      await accept(
        client.complete({
          headers,
          params,
          body: {
            generation,
            operationId: id,
            result: {
              status: "approval_required",
              data: { target: "Send" },
              screenshotBase64: "iVBORw0KGgo=",
            },
          },
        }),
        [200],
      );
    });
    const pending = await scenario.run(() => {
      return accept(
        client.get({ headers: agentHeaders, params: { operationId: id } }),
        [200],
      );
    });
    expect(pending.body.status).toBe("approval_required");
    expect(pending.body.result).toMatchObject({
      target: "Send",
      screenshotPhase: "before_input",
    });
    // Review remains possible after the ordinary 45-second dispatch deadline.
    mockNow(new Date(submitted.body.expiresAt).getTime() + 15_000);
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.validate({
          headers,
          params,
          body: { generation, operationId: id },
        }),
        [200],
      );
      await accept(
        client.complete({
          headers,
          params,
          body: {
            generation,
            operationId: id,
            result: { status: "approval_required", data: { target: "Send" } },
          },
        }),
        [200],
      );
    });
    const repeated = await scenario.run(() => {
      return accept(
        client.get({ headers: agentHeaders, params: { operationId: id } }),
        [200],
      );
    });
    expect(repeated.body.expiresAt).toBe(pending.body.expiresAt);
    mockNow(new Date(pending.body.expiresAt).getTime() + 1);
    const uncertain = await scenario.run(() => {
      return accept(
        client.get({ headers: agentHeaders, params: { operationId: id } }),
        [200],
      );
    });
    expect(uncertain.body.status).toBe("unknown");
    // A native result that arrives after review expiry cannot turn uncertainty
    // into a failure that invites replay, or overwrite the settled receipt.
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.complete({
          headers,
          params,
          body: {
            generation,
            operationId: id,
            result: {
              status: "succeeded",
              data: { nativeAcknowledged: true, outcomeVerified: false },
            },
          },
        }),
        [200],
      );
    });
    const lateReceipt = await scenario.run(() => {
      return accept(
        client.get({ headers: agentHeaders, params: { operationId: id } }),
        [200],
      );
    });
    expect(lateReceipt.body.status).toBe("unknown");
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.validate({
          headers,
          params,
          body: { generation, operationId: id },
        }),
        [403],
      );
    });
    const loggedOut = await scenario.run(() => {
      context.mocks.clerk.sessions.getSession.mockResolvedValue({
        id: sessionId,
        userId: actor.userId,
        status: "revoked",
      });
      return accept(
        client.get({ headers: agentHeaders, params: { operationId: id } }),
        [403],
      );
    });
    expect(loggedOut.body.error.message).toContain("session has ended");
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.grant({
          headers,
          body: { ...params, generation, threadId: thread.id, allow: false },
        }),
        [200],
      );
      await accept(
        client.grant({
          headers,
          body: { ...params, generation, threadId: thread.id, allow: true },
        }),
        [200],
      );
      await accept(
        client.validate({
          headers,
          params,
          body: { generation, operationId: id },
        }),
        [403],
      );
    });
    const retired = await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      return await accept(
        client.next({
          headers,
          params,
          body: {
            generation,
            activeRunId: run.runId,
            activeGrantId: submitted.body.grantId,
          },
        }),
        [200],
      );
    });
    expect(retired.body).toMatchObject({ operation: null, sessionEnded: true });
    const stale = await scenario.run(() => {
      return accept(
        client.create({
          headers: agentHeaders,
          body: { id: randomUUID(), action },
        }),
        [403],
      );
    });
    expect(stale.body.error.message).toContain("grant");
    // A completed/replaced Run must not leave a pending approval blocking the phone.
    const following = await scenario.launchRun(actor, undefined, thread.id);
    const followingHeaders = { authorization: `Bearer ${following.token}` };
    const followingId = randomUUID();
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.heartbeat({
          headers,
          params,
          body: { generation, ready: true },
        }),
        [200],
      );
    });
    await scenario.run(() => {
      return accept(
        client.create({
          headers: followingHeaders,
          body: { id: followingId, action: { kind: "observe" } },
        }),
        [200],
      );
    });
    const nextTask = await scenario.run(() => {
      authenticate(actor.userId, orgId, sessionId);
      return accept(
        client.next({
          headers,
          params,
          body: { generation, threadId: thread.id },
        }),
        [200],
      );
    });
    expect(nextTask.body.operation).toMatchObject({
      id: followingId,
      runId: following.runId,
      status: "running",
    });
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.complete({
          headers,
          params,
          body: {
            generation,
            operationId: followingId,
            result: {
              status: "succeeded",
              data: { bundleID: "com.apple.Preferences" },
            },
          },
        }),
        [200],
      );
    });
    const recovered = await scenario.run(() => {
      return accept(
        client.get({
          headers: followingHeaders,
          params: { operationId: followingId },
        }),
        [200],
      );
    });
    expect(recovered.body).toMatchObject({
      status: "succeeded",
      result: { bundleID: "com.apple.Preferences" },
    });
    const reviewId = randomUUID();
    await scenario.run(() => {
      return accept(
        client.create({
          headers: followingHeaders,
          body: { id: reviewId, action },
        }),
        [200],
      );
    });
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.next({
          headers,
          params,
          body: { generation, threadId: thread.id },
        }),
        [200],
      );
      await accept(
        client.complete({
          headers,
          params,
          body: {
            generation,
            operationId: reviewId,
            result: { status: "approval_required", data: { target: "Send" } },
          },
        }),
        [200],
      );
    });
    const stopped = await scenario.run(() => {
      return accept(
        client.create({
          headers: followingHeaders,
          body: { id: randomUUID(), action: { kind: "session.stop" } },
        }),
        [200],
      );
    });
    expect(stopped.body).toMatchObject({
      status: "succeeded",
      result: { admissionClosed: true, nativeAcknowledged: false },
    });
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.validate({
          headers,
          params,
          body: { generation, operationId: reviewId },
        }),
        [403],
      );
    });
    const closed = await scenario.run(() => {
      return accept(
        client.get({
          headers: followingHeaders,
          params: { operationId: reviewId },
        }),
        [200],
      );
    });
    expect(closed.body.status).toBe("unknown");
    const stopSignal = await scenario.run(() => {
      authenticate(actor.userId, orgId, sessionId);
      return accept(
        client.next({
          headers,
          params,
          body: {
            generation,
            threadId: thread.id,
            activeRunId: following.runId,
            activeGrantId: stopped.body.grantId,
          },
        }),
        [200],
      );
    });
    expect(stopSignal.body).toMatchObject({
      operation: null,
      sessionEnded: true,
      stopRequested: true,
    });
    await scenario.run(() => {
      return accept(
        client.create({
          headers: followingHeaders,
          body: { id: randomUUID(), action: { kind: "observe" } },
        }),
        [409],
      );
    });

    const beforeReplacement = await scenario.launchRun(
      actor,
      undefined,
      thread.id,
    );
    const beforeReplacementHeaders = {
      authorization: `Bearer ${beforeReplacement.token}`,
    };
    await scenario.run(async () => {
      authenticate(actor.userId, orgId, sessionId);
      await accept(
        client.heartbeat({
          headers,
          params,
          body: { generation, ready: true },
        }),
        [200],
      );
      const queued = await accept(
        client.create({
          headers: beforeReplacementHeaders,
          body: { id: randomUUID(), action: { kind: "observe" } },
        }),
        [200],
      );
      expect(queued.body.status).toBe("queued");
    });
    const replacement = await scenario.run(async () => {
      // Pause verification after the enqueue has read the old Chat grant.
      const checkedGrant = createDeferredPromise<void>(context.signal);
      const resumeEnqueue = createDeferredPromise<void>(context.signal);
      context.mocks.clerk.sessions.getSession.mockImplementationOnce(
        async () => {
          checkedGrant.resolve();
          await resumeEnqueue.promise;
          return { id: sessionId, userId: actor.userId, status: "active" };
        },
      );
      const enqueue = accept(
        client.create({
          headers: beforeReplacementHeaders,
          body: { id: randomUUID(), action: { kind: "observe" } },
        }),
        [409],
      );
      const reconnect = async () => {
        await checkedGrant.promise;
        const registered = await accept(
          client.register({ headers, body }),
          [200],
        );
        await accept(
          client.heartbeat({
            headers,
            params,
            body: { generation: registered.body.generation, ready: true },
          }),
          [200],
        );
        return registered;
      };
      const [deniedEnqueue, registered] = await joinAll([
        enqueue,
        reconnect().finally(() => {
          resumeEnqueue.resolve();
        }),
      ]);
      expect(deniedEnqueue.body.error.code).toBe("CONFLICT");
      return registered;
    });
    expect(replacement.body).toMatchObject({
      id: device.body.id,
      generation: generation + 1,
    });
    const replacementClaim = await scenario.run(() => {
      return accept(
        client.next({
          headers,
          params,
          body: { generation: replacement.body.generation },
        }),
        [200],
      );
    });
    expect(replacementClaim.body.operation).toBeNull();
    const afterReplacement = await scenario.launchRun(
      actor,
      undefined,
      thread.id,
    );
    const ungranted = await scenario.executionInput(
      actor,
      afterReplacement.runId,
    );
    expect(ungranted.appendSystemPrompt).toContain(
      "No phone is authorized for this Run",
    );
    const denied = await scenario.run(() => {
      return accept(
        client.create({
          headers: { authorization: `Bearer ${afterReplacement.token}` },
          body: { id: randomUUID(), action: { kind: "observe" } },
        }),
        [403],
      );
    });
    expect(denied.body.error.message).toContain(
      "Enable your phone in this chat's Connectors menu",
    );
  },
);
