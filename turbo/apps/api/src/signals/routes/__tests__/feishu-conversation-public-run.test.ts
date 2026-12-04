import { randomUUID } from "node:crypto";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddApi } from "./helpers/api-bdd";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createFeishuPublicInbox,
  expectFeishuFile,
  feishuFileKey,
  providerHistoryMessage,
} from "./helpers/public-feishu-inbox";

const context = testContext();
const callbacks = createWebhookCallbackApi(context);

test(
  "feishu-conversation-001 sends a billing recovery link when a running DM exhausts credits",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context);
    const incoming = inbox.message("Summarize the customer requests");
    const execution = await inbox.receive(incoming);
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 1,
        error: "insufficient_credits",
        failureReason: "insufficient_credits",
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    expect(
      JSON.stringify(inbox.installation.replies(incoming.messageId)),
    ).toContain("/?settings=billing");
  },
);

async function chatAndReply(platform: FeishuPlatform) {
  const inbox = await createFeishuPublicInbox(context, platform);
  const prompt = "Review the pending release tasks";
  const incoming = inbox.message(prompt);
  inbox.history.chat.push(
    providerHistoryMessage(
      "om_release_older",
      "The release is scheduled for Thursday",
    ),
    providerHistoryMessage("om_release_latest", "The checklist is ready", {
      order: 1_710_000_001_234,
    }),
    providerHistoryMessage(incoming.messageId, prompt, {
      order: 1_710_000_009_876,
    }),
  );
  const execution = await inbox.receive(incoming);
  expect(execution.prompt).toContain(prompt);
  expect(execution.appendSystemPrompt).toContain(
    "The release is scheduled for Thursday",
  );
  expect(execution.appendSystemPrompt).toContain("The checklist is ready");
  expect(execution.appendSystemPrompt).not.toContain(prompt);
  expect(JSON.stringify(await inbox.projected(execution))).toContain(
    `"kind":"${platform}"`,
  );
  expect(
    (await inbox.listed()).map(({ id }) => {
      return id;
    }),
  ).toStrictEqual([execution.runId]);
  await expect(
    inbox.listed(platform === "feishu" ? "lark" : "feishu"),
  ).resolves.toStrictEqual([]);
  expect(inbox.installation.reactionCount(incoming.messageId)).toBe(1);
  const answer = "The approval checklist is ready to review.";
  await inbox.finish(execution, answer);
  expect(
    JSON.stringify(inbox.installation.replies(incoming.messageId)),
  ).toContain(answer);
}

test(
  "feishu-conversation-003 projects Feishu DM history and sends the answer to that DM",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(chatAndReply("feishu")).resolves.toBeUndefined();
  },
);

async function mentionWithHistory(platform: FeishuPlatform) {
  const inbox = await createFeishuPublicInbox(context, platform);
  const root = "om_history_root";
  const previous = "om_history_reply";
  inbox.history.chat.push(
    providerHistoryMessage("om_previous_topic", "The recent release topic"),
  );
  inbox.history.thread.push(
    providerHistoryMessage(root, "Thread root question"),
    providerHistoryMessage(previous, "", {
      root,
      type: "file",
      body: { file_key: "fixture-history-file", file_name: "schedule.txt" },
      order: 1_710_000_009_876,
    }),
  );
  server.use(
    http.get(
      `${inbox.url}/messages/${previous}/resources/fixture-history-file`,
      () => {
        return HttpResponse.text("Release schedule", {
          headers: {
            "content-type": "application/octet-stream",
            "content-disposition": 'attachment; filename="schedule.txt"',
          },
        });
      },
    ),
  );
  const incoming = inbox.message("", {
    group: true,
    mention: true,
    root,
    thread: "omt_history_thread",
  });
  const execution = await inbox.receive(incoming);
  await incoming.deliver();
  expect(execution.prompt).toBe("@Nova");
  expect(
    (await inbox.listed()).map(({ id }) => {
      return id;
    }),
  ).toStrictEqual([execution.runId]);
  const note = execution.appendSystemPrompt ?? "";
  expect(note).toContain("The recent release topic");
  expect(note).toContain("Thread root question");
  expect(note).toContain("schedule.txt");
  const download = await accept(
    inbox.download(execution, feishuFileKey(note), previous, "file"),
    [200],
  );
  await expectFeishuFile(download.body, "Release schedule");
}

test(
  "feishu-conversation-007 dispatches one Feishu mention-only request with its downloadable thread history",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(mentionWithHistory("feishu")).resolves.toBeUndefined();
  },
);

test(
  "feishu-conversation-013 projects Lark DM history and sends the answer to that DM",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(chatAndReply("lark")).resolves.toBeUndefined();
  },
);

test(
  "feishu-conversation-017 dispatches one Lark mention-only request with its downloadable thread history",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(mentionWithHistory("lark")).resolves.toBeUndefined();
  },
);

test(
  "feishu-conversation-018 keeps Lark thread history when the independent channel history endpoint fails",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context, "lark");
    inbox.history.chatError = true;
    inbox.history.thread.push(
      providerHistoryMessage("om_lark_history_root", "Thread history survived"),
    );
    const execution = await inbox.receive(
      inbox.message("Continue this topic", {
        group: true,
        mention: true,
        root: "om_lark_history_root",
        thread: "omt_lark_recovery",
      }),
    );
    expect(execution.prompt).toBe("@Nova Continue this topic");
    expect(execution.appendSystemPrompt).toContain("Thread history survived");
  },
);

test(
  "feishu-conversation-010 attributes mentioned group replies to the triggering user",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const bdd = createBddApi(context);
    const orgId = `org_feishu_attr_${randomUUID()}`;
    const secondMember = {
      ...bdd.user({ orgId, orgRole: "org:member" }),
      orgId,
    };
    const secondOpenId = `ou_feishu_second_${randomUUID()}`;
    const inbox = await createFeishuPublicInbox(context, "feishu", {
      orgId,
      extraMembers: [{ user: secondMember, openId: secondOpenId }],
      skipPersonalModel: true,
    });

    const firstMention = inbox.message("establish group reply attribution", {
      group: true,
      mention: true,
    });
    const secondMention = inbox.message(
      "handle this group task as another user",
      {
        group: true,
        mention: true,
        author: secondOpenId,
        root: firstMention.messageId,
      },
    );
    const [firstRun, secondRun] = await inbox.owner.run(async () => {
      await Promise.all([firstMention.deliver(), secondMention.deliver()]);
      const [runA, runB] = await Promise.all([inbox.next(), inbox.next()]);
      return runA.prompt.includes("another user") ? [runB, runA] : [runA, runB];
    });

    const answer = "Canonical Feishu second group answer";
    await Promise.all([
      inbox.finish(firstRun),
      inbox.finish(secondRun, answer),
    ]);
    const serializedReplies = JSON.stringify(
      inbox.installation.replies(secondMention.messageId),
    );
    expect(serializedReplies).toContain(answer);
    expect(serializedReplies).toContain(
      `Reply to <at id=${secondOpenId}></at>`,
    );
  },
);
