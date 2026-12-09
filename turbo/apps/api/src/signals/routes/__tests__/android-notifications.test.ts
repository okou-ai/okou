import { randomUUID } from "node:crypto";
import { androidNotificationsContract } from "@okouai/api-contracts/contracts/android-notifications";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { androidNotificationsRoutes } from "../android-notifications";
import { createBddApi, type ApiTestUserOptions } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const api = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const notices = setupApp({ context, routes: androidNotificationsRoutes })(
  androidNotificationsContract,
);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function authenticateSession(userId: string, orgId: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return {
        userId,
        orgId,
        orgRole: "org:admin",
        sessionId: `sess_${userId}`,
      };
    },
  });
}

async function setupReadState() {
  bdd.acceptStorageWrites();
  api.acceptStorageDownloads();
  api.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await api.configureRunnerGroup();
  let clock = now();
  function advance() {
    clock += 1000;
    mockNow(clock);
  }
  async function member(options: ApiTestUserOptions = {}, paid = true) {
    const user = bdd.user(options);
    if (!user.orgId) {
      throw new Error("Expected a Chat member with an organization");
    }
    const actor = { ...user, orgId: user.orgId };
    const owner = publicRunOwner(context, actor, {
      continueAcceptedOperations: true,
    });
    await owner.run(async () => {
      if (paid) {
        await api.grantProEntitlement(actor);
        await api.ensurePersonalSubscriptionModel(actor);
      } else {
        await bdd.bootstrapLimitedFreeOnboarding(actor);
      }
    });
    async function start(prompt: string, threadId?: string) {
      advance();
      const sent = await owner.run(() => {
        return chat.sendAndLaunch(actor, { prompt, threadId });
      });
      const execution = await owner.run(async () => {
        const input = await api.executionInput(sent.runId);
        owner.rememberExecution(sent.runId, input.sandboxToken);
        return input;
      });
      async function finish() {
        advance();
        await owner.run(async () => {
          await callbacks.requestAgentComplete(
            {
              runId: sent.runId,
              exitCode: 0,
              completion: {
                cliAgentType: execution.cliAgentType ?? "claude-code",
                cliAgentSessionId: execution.piSessionId ?? sent.threadId,
                cliAgentSessionHistoryDisposition: "native_only",
              },
            },
            { authorization: `Bearer ${execution.sandboxToken}` },
            [200],
          );
          await flushWaitUntilForTest();
        });
      }
      return { runId: sent.runId, threadId: sent.threadId, finish };
    }
    async function completed(prompt: string, threadId?: string) {
      const run = await start(prompt, threadId);
      await run.finish();
      return run;
    }
    return { actor, start, completed };
  }
  return { member };
}

type NotificationReceipt = Parameters<
  typeof notices.reconcile
>[0]["body"]["notifications"][number];

async function reconcile(
  actor: { userId: string; orgId: string },
  notifications: NotificationReceipt[],
) {
  authenticateSession(actor.userId, actor.orgId);
  return (
    await accept(
      notices.reconcile({
        headers,
        body: { notifications },
      }),
      [200],
    )
  ).body;
}

function receipt(
  identifier: string,
  run: { threadId: string; runId: string },
): NotificationReceipt {
  return { identifier, threadId: run.threadId, runId: run.runId };
}

test("android-notifications-001 requires an app session and returns empty removals for an empty batch", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, orgRole: "org:admin" };
    },
  });
  const sessionless = await accept(
    notices.reconcile({ headers, body: { notifications: [] } }),
    [403],
  );
  expect(sessionless.body.error.code).toBe("FORBIDDEN");

  await expect(reconcile({ userId, orgId }, [])).resolves.toStrictEqual({
    removeIdentifiers: [],
  });
});

test(
  "android-notifications-002 reconciles read, muted, archived, foreign, missing, and cross-workspace Android notifications",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { member } = await setupReadState();
    const owner = await member();
    const otherWorkspace = await member({ userId: owner.actor.userId }, false);
    const foreignOwner = await member({}, false);

    const olderRead = await owner.completed("Draft Android release notes");
    await chat.markThreadRead(owner.actor, olderRead.threadId);
    const newerUnread = await owner.completed(
      "Add follow-up checklist items",
      olderRead.threadId,
    );
    const inProgress = await owner.start("Inspect active run without terminal");
    const otherWorkspaceUnread = await otherWorkspace.completed(
      "Review second workspace output",
    );
    const foreign = await foreignOwner.completed("Private foreign workspace");

    const delivered = [
      receipt("older-read", olderRead),
      receipt("newer-unread", newerUnread),
      receipt("in-progress", inProgress),
      receipt("other-workspace", otherWorkspaceUnread),
      receipt("foreign", foreign),
      receipt("missing", { threadId: randomUUID(), runId: randomUUID() }),
    ];

    await expect(reconcile(owner.actor, delivered)).resolves.toStrictEqual({
      removeIdentifiers: ["older-read", "foreign", "missing"],
    });

    await chat.requestSetThreadArchived(
      owner.actor,
      inProgress.threadId,
      true,
      [204],
    );
    await chat.requestSetThreadMuted(
      otherWorkspace.actor,
      otherWorkspaceUnread.threadId,
      true,
      [204],
    );

    await expect(reconcile(owner.actor, delivered)).resolves.toStrictEqual({
      removeIdentifiers: [
        "older-read",
        "in-progress",
        "other-workspace",
        "foreign",
        "missing",
      ],
    });
    await expect(
      chat.listUnreadChatThreadIds(foreignOwner.actor),
    ).resolves.toContain(foreign.threadId);
  },
);
