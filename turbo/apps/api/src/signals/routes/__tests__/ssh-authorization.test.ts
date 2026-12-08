import { randomUUID } from "node:crypto";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { sshHostsContract } from "@okouai/api-contracts/contracts/ssh-access";
import { sshAuthorizationContract } from "@okouai/api-contracts/contracts/ssh-authorization";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { chatThreadRoutes } from "../chat-threads";
import { sshAccessRoutes } from "../ssh-access";
import { sshAuthorizationRoutes } from "../ssh-authorization";
import { sshConnectionsRoutes } from "../ssh-connections";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";

const context = testContext();
const store = createStore();
const sessionHeaders = Object.freeze({
  authorization: "Bearer clerk-session",
});

const sshConnectionsApi = setupApp({
  context,
  routes: sshConnectionsRoutes,
})(sshConnectionsContract);
const chatRemoteAccessApi = setupApp({
  context,
  routes: chatRemoteAccessRoutes,
})(chatRemoteAccessContract);
const sshAuthApi = setupApp({
  context,
  routes: sshAuthorizationRoutes,
})(sshAuthorizationContract);
const sshHostsApi = setupApp({
  context,
  routes: sshAccessRoutes,
})(sshHostsContract);
const chatThreadsApi = setupApp({
  context,
  routes: chatThreadRoutes,
})(chatThreadsContract);

function signIn(actor: ApiTestUser): void {
  if (!actor.orgId) {
    throw new Error("Expected actor organization");
  }
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole ?? "org:admin",
  );
}

async function setupActiveSshRun(options: {
  readonly disableOverride?: boolean;
}) {
  useSecretKmsProbe();
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chats = createChatFilesBddApi(context);
  const chatCallbacks = createChatCallbacksApi(context);
  const webhooks = createWebhookCallbackApi(context);
  bdd.acceptStorageWrites();
  chatCallbacks.acceptChatObjectStorage();
  chatCallbacks.disableVapid();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-ssh-auth-key");

  const actor = bdd.user({ orgRole: "org:admin" });
  if (!actor.orgId) {
    throw new Error("Expected organization owner");
  }
  const [runnerGroup] = await Promise.all([
    runs.configureRunnerGroup({ maxConcurrent: 4 }),
    deliverOrganizationCreated(context, actor),
    store.set(
      seedOrgMembership$,
      { orgId: actor.orgId, userId: actor.userId, role: "admin" },
      context.signal,
    ),
    updateFeatureSwitchesForUser(
      context,
      { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
      { [FeatureSwitchKey.RemoteDevices]: false },
    ),
  ]);
  signIn(actor);

  const connectionId = randomUUID();
  const [createdHost, sent] = await Promise.all([
    accept(
      sshConnectionsApi.create({
        headers: sessionHeaders,
        body: {
          id: connectionId,
          displayName: "Work Mac",
          host: "ssh.example.com",
          credential: inlineSshKey("deploy", `key-${randomUUID()}`),
        },
      }),
      [201],
    ),
    chats.requestSendEvent(
      actor,
      {
        prompt: "Check deployment status on Work Mac",
        clientEventId: randomUUID(),
        model: null,
      },
      [201],
    ),
  ]);
  await flushWaitUntilForTest();
  const dispatch = runs.receivedDispatches(runnerGroup).at(-1);
  const agentToken = dispatch?.executionContext.platformEnvironment.OKOU_TOKEN;
  if (!dispatch || !agentToken || !("threadId" in sent.body)) {
    throw new Error("Expected an active dispatched chat Run");
  }
  const threadId = sent.body.threadId;
  if (options.disableOverride) {
    await accept(
      chatRemoteAccessApi.setThreadOverride({
        headers: sessionHeaders,
        params: { threadId, protocol: "ssh", connectionId },
        body: { enabled: false },
      }),
      [200],
    );
  }

  const completeRun = async () => {
    const sandboxHeaders = {
      authorization: `Bearer ${dispatch.executionContext.sandboxToken}`,
    };
    const cliAgentType = dispatch.executionContext.cliAgentType;
    await webhooks.requestAgentEvents(
      {
        runId: dispatch.executionContext.runId,
        events: [{ type: "system", sequenceNumber: 0 }],
      },
      sandboxHeaders,
      [200],
    );
    await webhooks.requestAgentComplete(
      {
        runId: dispatch.executionContext.runId,
        exitCode: 0,
        lastEventSequence: 0,
        completion: {
          cliAgentType:
            cliAgentType === "pi"
              ? "pi"
              : cliAgentType === "codex"
                ? "codex"
                : cliAgentType === "antigravity"
                  ? "antigravity"
                  : "claude-code",
          cliAgentSessionId: dispatch.executionContext.piSessionId ?? threadId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      sandboxHeaders,
      [200],
    );
    await flushWaitUntilForTest();
  };

  return {
    bdd,
    runs,
    actor,
    orgId: actor.orgId,
    runnerGroup,
    threadId,
    connectionId,
    createdHost: createdHost.body,
    agentHeaders: { authorization: `Bearer ${agentToken}` },
    completeRun,
  };
}

describe("SSH chat authorization", () => {
  it(
    "ssh-authorization-001 approves just this host in this chat and enqueues one continuation across repeated decisions",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupActiveSshRun({ disableOverride: true });

      const requestBody = {
        connectionId: setup.connectionId,
        reason: "Inspect release logs on Work Mac",
        callbackPrompt: "Continue checking release logs on Work Mac",
      };
      const firstRequest = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: requestBody,
        }),
        [200],
      );
      const repeatedRequest = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: requestBody,
        }),
        [200],
      );
      expect(firstRequest.body).toMatchObject({
        status: "pending",
        enabled: false,
        approvalBlockedReason: "run_active",
        username: "deploy",
      });
      expect(repeatedRequest.body.id).toBe(firstRequest.body.id);

      const authId = firstRequest.body.id;
      signIn(setup.actor);
      const [memberDuringRun, agentDuringRun] = await Promise.all([
        accept(
          sshAuthApi.approve({
            headers: sessionHeaders,
            params: { id: authId },
            body: {},
          }),
          [409],
        ),
        accept(
          sshAuthApi.approve({
            headers: setup.agentHeaders,
            params: { id: authId },
            body: {},
          }),
          [401, 403],
        ),
      ]);
      expect(memberDuringRun.status).toBe(409);
      expect([401, 403]).toContain(agentDuringRun.status);

      await setup.completeRun();
      const dispatchesBeforeApprove = setup.runs.receivedDispatches(
        setup.runnerGroup,
      ).length;

      signIn(setup.actor);
      const [approveOne, approveTwo] = await Promise.all([
        accept(
          sshAuthApi.approve({
            headers: sessionHeaders,
            params: { id: authId },
            body: {},
          }),
          [200],
        ),
        accept(
          sshAuthApi.approve({
            headers: sessionHeaders,
            params: { id: authId },
            body: {},
          }),
          [200],
        ),
      ]);
      await flushWaitUntilForTest();
      expect(approveOne.body).toMatchObject({
        status: "approved",
        enabled: true,
        continuationPending: false,
      });
      expect(approveTwo.body).toMatchObject({
        status: "approved",
        enabled: true,
        continuationPending: false,
      });

      const dispatchesAfterApprove = setup.runs.receivedDispatches(
        setup.runnerGroup,
      );
      expect(dispatchesAfterApprove).toHaveLength(dispatchesBeforeApprove + 1);
      const continuation = dispatchesAfterApprove.at(-1);
      const continuationToken =
        continuation?.executionContext.platformEnvironment.OKOU_TOKEN;
      if (!continuationToken) {
        throw new Error("Expected OKOU_TOKEN on continuation Run");
      }

      const [hostsInContinuation, extraApprove, otherThread] =
        await Promise.all([
          accept(
            sshHostsApi.list({
              headers: { authorization: `Bearer ${continuationToken}` },
            }),
            [200],
          ),
          accept(
            sshAuthApi.approve({
              headers: sessionHeaders,
              params: { id: authId },
              body: {},
            }),
            [200],
          ),
          accept(
            chatThreadsApi.create({
              headers: sessionHeaders,
              body: { title: "Unrelated thread" },
            }),
            [201],
          ),
        ]);
      expect(hostsInContinuation.body.hosts).toContainEqual(
        expect.objectContaining({
          id: setup.connectionId,
          availability: { status: "ready" },
        }),
      );
      expect(extraApprove.status).toBe(200);

      const [otherThreadAccess, originalThreadAccess] = await Promise.all([
        accept(
          chatRemoteAccessApi.listThreadAccess({
            headers: sessionHeaders,
            params: { threadId: otherThread.body.id },
          }),
          [200],
        ),
        accept(
          chatRemoteAccessApi.listThreadAccess({
            headers: sessionHeaders,
            params: { threadId: setup.threadId },
          }),
          [200],
        ),
      ]);
      expect(otherThreadAccess.body.ssh).toContainEqual(
        expect.objectContaining({
          connectionId: setup.connectionId,
          enabled: false,
        }),
      );
      expect(originalThreadAccess.body.ssh).toContainEqual(
        expect.objectContaining({
          connectionId: setup.connectionId,
          enabled: true,
          source: "override",
          defaultEnabled: false,
        }),
      );

      await accept(
        chatRemoteAccessApi.setThreadOverride({
          headers: sessionHeaders,
          params: {
            threadId: setup.threadId,
            protocol: "ssh",
            connectionId: setup.connectionId,
          },
          body: { enabled: false },
        }),
        [200],
      );
      const [afterDisable, approveAfterDisable] = await Promise.all([
        accept(
          sshAuthApi.get({
            headers: sessionHeaders,
            params: { id: authId },
          }),
          [200],
        ),
        accept(
          sshAuthApi.approve({
            headers: sessionHeaders,
            params: { id: authId },
            body: {},
          }),
          [409],
        ),
      ]);
      expect(afterDisable.body.status).toBe("revoked");
      expect(approveAfterDisable.status).toBe(409);
    },
  );

  it(
    "ssh-authorization-003 requires fresh review after a host configuration change and hides requests from other owners",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupActiveSshRun({ disableOverride: false });
      const created = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: {
            connectionId: setup.connectionId,
            reason: "Run diagnostics on Work Mac",
            callbackPrompt: "Continue diagnostics on Work Mac",
          },
        }),
        [200],
      );
      await setup.completeRun();

      const colleague = setup.bdd.user({
        orgId: setup.orgId,
        orgRole: "org:member",
      });
      await store.set(
        seedOrgMembership$,
        { orgId: setup.orgId, userId: colleague.userId, role: "member" },
        context.signal,
      );
      await updateFeatureSwitchesForUser(
        context,
        {
          userId: colleague.userId,
          orgId: setup.orgId,
          orgRole: colleague.orgRole,
        },
        { [FeatureSwitchKey.RemoteDevices]: false },
      );
      signIn(colleague);
      const colleagueRead = await accept(
        sshAuthApi.get({
          headers: sessionHeaders,
          params: { id: created.body.id },
        }),
        [404],
      );
      expect(colleagueRead.status).toBe(404);

      signIn(setup.actor);
      const updated = await accept(
        sshConnectionsApi.update({
          headers: sessionHeaders,
          params: { connectionId: setup.connectionId },
          body: {
            host: "replacement.example.com",
            expectedGeneration: setup.createdHost.generation,
          },
        }),
        [200],
      );
      expect(updated.body.host).toBe("replacement.example.com");

      const [staleRead, staleApprove] = await Promise.all([
        accept(
          sshAuthApi.get({
            headers: sessionHeaders,
            params: { id: created.body.id },
          }),
          [200],
        ),
        accept(
          sshAuthApi.approve({
            headers: sessionHeaders,
            params: { id: created.body.id },
            body: {},
          }),
          [409],
        ),
      ]);
      expect(staleRead.body).toMatchObject({
        status: "stale",
        enabled: false,
        approvalBlockedReason: "host_changed",
      });
      expect(staleApprove.status).toBe(409);
    },
  );

  it(
    "ssh-authorization-005 revokes approved access through the review endpoint and keeps repeated decisions safe",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupActiveSshRun({ disableOverride: false });
      const created = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: {
            connectionId: setup.connectionId,
            reason: "Restart background worker on Work Mac",
            callbackPrompt: "Continue worker check on Work Mac",
          },
        }),
        [200],
      );
      await setup.completeRun();

      signIn(setup.actor);
      const approved = await accept(
        sshAuthApi.approve({
          headers: sessionHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(approved.body.status).toBe("approved");

      const continuation = setup.runs
        .receivedDispatches(setup.runnerGroup)
        .at(-1);
      expect(continuation?.executionContext.appendSystemPrompt).toContain(
        "okou ssh request-access <connection-id> --reason <purpose>",
      );
      expect(continuation?.executionContext.appendSystemPrompt).toContain(
        "attach continuation only to the SSH request",
      );

      const firstRevoke = await accept(
        sshAuthApi.revoke({
          headers: sessionHeaders,
          params: { id: created.body.id },
          body: {},
        }),
        [200],
      );
      expect(firstRevoke.body).toMatchObject({
        status: "revoked",
        enabled: false,
        continuationPending: false,
      });

      const [threadAccess, secondRevoke, approveAfterRevoke] =
        await Promise.all([
          accept(
            chatRemoteAccessApi.listThreadAccess({
              headers: sessionHeaders,
              params: { threadId: setup.threadId },
            }),
            [200],
          ),
          accept(
            sshAuthApi.revoke({
              headers: sessionHeaders,
              params: { id: created.body.id },
              body: {},
            }),
            [200],
          ),
          accept(
            sshAuthApi.approve({
              headers: sessionHeaders,
              params: { id: created.body.id },
              body: {},
            }),
            [409],
          ),
        ]);
      expect(threadAccess.body.ssh).toContainEqual(
        expect.objectContaining({
          connectionId: setup.connectionId,
          enabled: false,
          source: "override",
        }),
      );
      expect(secondRevoke.body.status).toBe("revoked");
      expect(approveAfterRevoke.status).toBe(409);
    },
  );

  it(
    "pf-271 directs device-mode Runs to Remote Devices and keeps legacy requests available when the switch is off",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupActiveSshRun({ disableOverride: false });
      const actorOrgId = setup.actor.orgId;
      if (!actorOrgId) {
        throw new Error("Expected organization ID for SSH actor");
      }
      const switchActor = {
        userId: setup.actor.userId,
        orgId: actorOrgId,
        orgRole: setup.actor.orgRole,
      };

      // With RemoteDevices off, legacy SSH authorization creation succeeds.
      const legacy = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: {
            connectionId: setup.connectionId,
            reason: "Check service status on Work Mac",
            callbackPrompt: "Continue checking service status on Work Mac",
          },
        }),
        [200],
      );
      expect(legacy.body).toMatchObject({
        connectionId: setup.connectionId,
        status: "pending",
      });

      // Turning RemoteDevices on directs agent Runs to okou remote request-access (409).
      await updateFeatureSwitchesForUser(context, switchActor, {
        [FeatureSwitchKey.RemoteDevices]: true,
      });
      const deviceMode = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: {
            connectionId: setup.connectionId,
            reason: "Check service status under Remote Devices",
            callbackPrompt: "Continue after Remote Device access approval",
          },
        }),
        [409],
      );
      expect(deviceMode.body).toMatchObject({
        error: {
          code: "REMOTE_DEVICE_ACCESS_REQUIRED",
          message: expect.stringContaining("okou remote request-access"),
        },
      });

      // Turning RemoteDevices back off restores legacy SSH authorization creation.
      await updateFeatureSwitchesForUser(context, switchActor, {
        [FeatureSwitchKey.RemoteDevices]: false,
      });
      const restored = await accept(
        sshAuthApi.create({
          headers: setup.agentHeaders,
          body: {
            connectionId: setup.connectionId,
            reason: "Retry legacy SSH request after switch off",
            callbackPrompt: "Continue legacy SSH check on Work Mac",
          },
        }),
        [200],
      );
      expect(restored.body).toMatchObject({
        connectionId: setup.connectionId,
        status: "pending",
      });
    },
  );
});
