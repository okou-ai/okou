import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadRoutes } from "../chat-threads";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { vncHostsContract } from "@okouai/api-contracts/contracts/vnc-access";
import { vncAuthorizationContract } from "@okouai/api-contracts/contracts/vnc-authorization";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { vncAccessRoutes } from "../vnc-access";
import { vncAuthorizationRoutes } from "../vnc-authorization";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import {
  createVncRuntimeApi,
  vncConnectionBody,
  initializeVncRuntimeTest,
} from "./helpers/vnc-runtime";

const context = testContext();
const bdd = createBddApi(context);
const runtime = createVncRuntimeApi(context);
const authorization = setupApp({ context, routes: vncAuthorizationRoutes })(
  vncAuthorizationContract,
);
const threads = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadsContract,
);
const remote = setupApp({ context, routes: chatRemoteAccessRoutes })(
  chatRemoteAccessContract,
);
const hosts = setupApp({ context, routes: vncAccessRoutes })(vncHostsContract);
const runs = createRunsApi(context);
const callback = "Continue reviewing my desktop settings";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function agent(token: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return { authorization: `Bearer ${token}` };
}

async function pending(
  requiredPermissions: {
    connectorSlug: "cloudflare";
    permission: string;
  }[] = [],
) {
  initializeVncRuntimeTest();
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected organization owner");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
    { [FeatureSwitchKey.RemoteDevices]: false },
  );
  const host = (
    await accept(
      runtime.connections().create({
        headers: session(actor),
        body: { ...vncConnectionBody(), displayName: "Work Mac" },
      }),
      [201],
    )
  ).body;
  const run = await owner.sendChatRun(actor, {
    prompt: "Review my saved desktop settings",
  });
  const execution = await owner.executionInput(run.runId);
  const token = okouTokenFromExecution(execution);
  const params = {
    threadId: run.threadId,
    protocol: "vnc" as const,
    connectionId: host.id,
  };
  function setEnabled(enabled: boolean) {
    return accept(
      remote.setThreadOverride({
        headers: session(actor),
        params,
        body: { enabled },
      }),
      [200],
    );
  }
  await setEnabled(false);
  const body = {
    connectionId: host.id,
    reason: "Review the saved desktop",
    callbackPrompt: callback,
    requiredPermissions,
  };
  function request() {
    return accept(authorization.create({ headers: agent(token), body }), [200]);
  }
  const created = await request();
  const review = { id: created.body.id };
  async function finish() {
    const webhooks = createWebhookCallbackApi(context);
    const headers = { authorization: `Bearer ${execution.sandboxToken}` };
    await webhooks.requestAgentEvents(
      { runId: run.runId, events: [{ type: "system", sequenceNumber: 0 }] },
      headers,
      [200],
    );
    await webhooks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        lastEventSequence: 0,
        completion: {
          cliAgentType: execution.cliAgentType,
          cliAgentSessionId: execution.piSessionId ?? run.threadId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
    await expect(
      runs.readThreadRunOutcome(actor, run.threadId, run.runId),
    ).resolves.toMatchObject({
      status: "completed",
    });
  }
  return {
    owner,
    actor,
    host,
    run,
    token,
    setEnabled,
    request,
    created,
    review,
    finish,
  };
}

test(
  "vnc-authorization-002 requires companion connector permission and keeps repeated denials idempotent",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await pending([
      { connectorSlug: "cloudflare", permission: "dns.write" },
    ]);
    await scene.finish();
    const { actor, review } = scene;
    await expect(
      authorization.get({ headers: session(actor), params: review }),
    ).resolves.toMatchObject({
      status: 200,
      body: { approvalBlockedReason: "permissions_required" },
    });
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [409],
    );
    for (const delivery of [1, 2]) {
      const result = await accept(
        authorization.deny({
          headers: session(actor),
          params: review,
          body: {},
        }),
        [200],
      );
      expect(result.body).toMatchObject({
        status: "denied",
        enabled: false,
        continuationPending: false,
      });
      expect(result.body.id).toBe(scene.created.body.id);
      if (delivery === 1) {
        continue;
      }
      await expect(
        remote.listThreadAccess({
          headers: session(actor),
          params: { threadId: scene.run.threadId },
        }),
      ).resolves.toMatchObject({
        body: { vnc: [{ connectionId: scene.host.id, enabled: false }] },
      });
    }
  },
);

test(
  "vnc-authorization-003 hides the review from another owner and requires a fresh review after the host moves",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await pending();
    await scene.finish();
    const { actor, review, host } = scene;
    const peer = bdd.user({ orgId: actor.orgId, orgRole: "org:member" });
    await accept(
      authorization.get({ headers: session(peer), params: review }),
      [404],
    );
    await accept(
      runtime.connections().update({
        headers: session(actor),
        params: { connectionId: host.id },
        body: {
          expectedGeneration: host.generation,
          host: "changed-desktop.example.test",
        },
      }),
      [200],
    );
    await expect(
      authorization.get({ headers: session(actor), params: review }),
    ).resolves.toMatchObject({
      status: 200,
      body: {
        status: "stale",
        enabled: false,
        approvalBlockedReason: "host_changed",
      },
    });
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [409],
    );
  },
);

test(
  "vnc-authorization-004 expires an unapproved host request at its public review deadline",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await pending();
    await scene.finish();
    mockNow(Date.parse(scene.created.body.requestExpiresAt) + 1000);
    const { actor, review } = scene;
    await expect(
      authorization.get({ headers: session(actor), params: review }),
    ).resolves.toMatchObject({
      status: 200,
      body: { status: "expired", enabled: false },
    });
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [410],
    );
  },
);

test(
  "vnc-authorization-001 (1/2) queues just one continuation across repeated owner approvals",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await pending();
    const { actor, review } = scene;
    expect(scene.created.body).toMatchObject({
      status: "pending",
      enabled: false,
      approvalBlockedReason: "run_active",
      requiredSshHosts: [],
    });
    await expect(scene.request()).resolves.toMatchObject({
      body: { id: review.id },
    });
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [409],
    );
    await accept(
      authorization.approve({
        headers: agent(scene.token),
        params: review,
        body: {},
      }),
      [401, 403],
    );
    await scene.finish();
    const approvalHeaders = session(actor);
    const approved = await Promise.all(
      [1, 2].map(() => {
        return accept(
          authorization.approve({
            headers: approvalHeaders,
            params: review,
            body: {},
          }),
          [200],
        );
      }),
    );
    for (const response of approved) {
      expect(response.body).toMatchObject({
        status: "approved",
        enabled: true,
        continuationPending: false,
      });
    }
    await flushWaitUntilForTest();
    const events = await readProjectedChatEvents(context, {
      threadId: scene.run.threadId,
      headers: session(actor),
    });
    const messages = events.filter((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.userMessage?.parts.some((part) => {
          return part.type === "text" && part.text.includes(callback);
        })
      );
    });
    const continued = [
      ...new Set(
        messages.flatMap(({ runId }) => {
          return runId && runId !== scene.run.runId ? [runId] : [];
        }),
      ),
    ];
    expect(continued).toHaveLength(1);
    const [continuationId] = continued;
    if (!continuationId) {
      throw new Error("Expected the approved continuation Run");
    }
    const continuation = await scene.owner.executionInput(continuationId);
    const directory = await accept(
      hosts.list({
        headers: agent(okouTokenFromExecution(continuation)),
      }),
      [200],
    );
    expect(directory.body.hosts).toContainEqual(
      expect.objectContaining({
        id: scene.host.id,
        availability: { status: "ready" },
      }),
    );
  },
);

test(
  "vnc-authorization-001 (2/2) scopes approval to one Chat and revokes its request when the owner disables the desktop",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await pending();
    const { actor, review } = scene;
    await scene.finish();
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [200],
    );
    await flushWaitUntilForTest();
    const continued = await runs.nextReceivedExecution(scene.owner.runnerGroup);
    scene.owner.rememberExecution(continued.runId, continued.sandboxToken);
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [200],
    );
    const independent = await accept(
      threads.create({ headers: session(actor), body: {} }),
      [201],
    );
    await expect(
      remote.listThreadAccess({
        headers: session(actor),
        params: { threadId: independent.body.id },
      }),
    ).resolves.toMatchObject({
      body: {
        vnc: [
          { connectionId: scene.host.id, enabled: false, source: "default" },
        ],
      },
    });
    await expect(
      remote.listHostDefaults({ headers: session(actor) }),
    ).resolves.toMatchObject({
      body: { vnc: [{ connectionId: scene.host.id, defaultEnabled: false }] },
    });
    await expect(
      remote.listThreadAccess({
        headers: session(actor),
        params: { threadId: scene.run.threadId },
      }),
    ).resolves.toMatchObject({
      body: {
        vnc: [
          {
            connectionId: scene.host.id,
            enabled: true,
            source: "override",
            defaultEnabled: false,
          },
        ],
      },
    });
    await scene.setEnabled(false);
    await expect(
      authorization.get({ headers: session(actor), params: review }),
    ).resolves.toMatchObject({
      status: 200,
      body: { status: "revoked" },
    });
    await accept(
      authorization.approve({
        headers: session(actor),
        params: review,
        body: {},
      }),
      [409],
    );
  },
);
