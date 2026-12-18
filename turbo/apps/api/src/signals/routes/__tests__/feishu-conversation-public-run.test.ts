import { randomUUID } from "node:crypto";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { addPersonalSubscription } from "./helpers/personal-subscription";
import {
  createFeishuPublicInbox,
  expectFeishuFile,
  feishuFileKey,
  feishuThread,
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
  await updateFeatureSwitchesForUser(context, inbox.admin, {
    [FeatureSwitchKey.MarkdownHtmlPreview]: true,
  });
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
  expect(execution.prompt).toContain("The release is scheduled for Thursday");
  expect(execution.prompt).toContain("The checklist is ready");
  expect(execution.appendSystemPrompt).not.toContain(prompt);
  expect(execution.appendSystemPrompt).not.toContain("html-preview");
  expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).not.toContain(
    "html-preview",
  );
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
  const replies = inbox.installation.replies(incoming.messageId);
  expect(replies).toHaveLength(1);
  expect(JSON.parse(replies[0]?.content ?? "")).toMatchObject({
    body: {
      elements: [
        { tag: "markdown", content: answer },
        { tag: "hr" },
        {
          tag: "markdown",
          content: "<font color='grey'>*Fable 5.1 Max*</font>",
          text_size: "notation",
        },
      ],
    },
  });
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
  expect(execution.prompt.endsWith("@Nova")).toBeTruthy();
  expect(
    (await inbox.listed()).map(({ id }) => {
      return id;
    }),
  ).toStrictEqual([execution.runId]);
  const note = execution.prompt;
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

test.each([
  {
    rejected: "chat",
    available: "thread",
    status: 400,
    code: 230_027,
    reason: "insufficient permissions",
  },
  {
    rejected: "thread",
    available: "chat",
    status: 200,
    code: 230_001,
    reason: "invalid request parameter",
  },
] as const)(
  "feishu-conversation-018 keeps Lark $available history when the provider rejects $rejected history",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ rejected, available, status, code, reason }) => {
    const inbox = await createFeishuPublicInbox(context, "lark");
    const privateDetail = "private value from the rejected request";
    inbox.history.errors.set(
      rejected,
      HttpResponse.json({ code, msg: privateDetail }, { status }),
    );
    inbox.history[available].push(
      providerHistoryMessage(
        "om_previous_message",
        "Keep the original launch date",
      ),
    );
    const execution = await inbox.receive(
      inbox.message("Continue this topic", {
        group: true,
        mention: true,
        root: "om_lark_history_root",
        thread: "omt_lark_recovery",
      }),
    );
    expect(execution.prompt.endsWith("@Nova Continue this topic")).toBeTruthy();
    const note = execution.prompt;
    expect(note).toContain("Keep the original launch date");
    expect(note).toContain(
      rejected === "chat"
        ? "Chat history could not be loaded"
        : "Thread history could not be loaded",
    );
    expect(note).toContain(`HTTP ${status} (${reason}, code ${code})`);
    expect(note).not.toContain(privateDetail);
  },
);

test(
  "feishu-conversation-019 dispatches the current Lark group message when neither history source is readable",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context, "lark");
    inbox.history.errors.set(
      "chat",
      HttpResponse.text("private upstream error page", { status: 400 }),
    );
    inbox.history.errors.set(
      "thread",
      HttpResponse.json(
        { code: 230_002, msg: "x".repeat(20 * 1024) },
        { status: 502 },
      ),
    );
    const execution = await inbox.receive(
      inbox.message("Review this update", {
        group: true,
        mention: true,
        thread: "omt_unavailable_history",
      }),
    );
    expect(execution.prompt.endsWith("@Nova Review this update")).toBeTruthy();
    expect(execution.prompt).toContain(
      "Chat history could not be loaded. Lark returned HTTP 400 (unknown reason)",
    );
    expect(execution.prompt).toContain(
      "Thread history could not be loaded. Lark returned HTTP 502 (unknown reason)",
    );
    expect(execution.prompt).not.toContain("private upstream error page");
  },
);

test(
  "feishu-conversation-020 dispatches a new Lark DM with an empty history and no failure notice",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context, "lark");
    const execution = await inbox.receive(
      inbox.message("Start our first conversation"),
    );
    expect(execution.prompt).toBe("Start our first conversation");
    expect(execution.prompt).not.toContain("history could not be loaded");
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
    const replies = inbox.installation.replies(secondMention.messageId);
    expect(replies).toHaveLength(1);
    expect(JSON.parse(replies[0]?.content ?? "")).toMatchObject({
      body: {
        elements: [
          { tag: "markdown", content: answer },
          { tag: "hr" },
          {
            tag: "markdown",
            content: `<font color='grey'>*Reply to <at id=${secondOpenId}></at>*</font>`,
            text_size: "notation",
          },
        ],
      },
    });
  },
);

test(
  "feishu-conversation-021 hides auto model footers and formats effort and fast tier for explicit models",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const inbox = await createFeishuPublicInbox(context, "feishu", {
      skipPersonalModel: true,
    });
    const autoIncoming = inbox.message("Summarize today's notes");
    const autoRun = await inbox.receive(autoIncoming);
    const autoAnswer = "Notes summarized.";
    await inbox.finish(autoRun, autoAnswer);
    const autoReplies = inbox.installation.replies(autoIncoming.messageId);
    expect(autoReplies).toHaveLength(1);
    expect(JSON.parse(autoReplies[0]?.content ?? "")).toMatchObject({
      body: {
        elements: [{ tag: "markdown", content: autoAnswer }],
      },
    });

    await addPersonalSubscription(context, inbox.admin, "codex-oauth-token");
    await createChatFilesBddApi(context).updateThreadModelSelection(
      inbox.admin,
      feishuThread(autoRun),
      "gpt-6-luna",
      { codexServiceTier: "fast", reasoningEffort: "xhigh" },
    );

    const fastIncoming = inbox.message("Draft the release announcement");
    const fastRun = await inbox.receive(fastIncoming);
    const fastAnswer = "Release announcement draft ready.";
    await inbox.finish(fastRun, fastAnswer);
    const fastReplies = inbox.installation.replies(fastIncoming.messageId);
    expect(fastReplies).toHaveLength(1);
    expect(JSON.parse(fastReplies[0]?.content ?? "")).toMatchObject({
      body: {
        elements: [
          { tag: "markdown", content: fastAnswer },
          { tag: "hr" },
          {
            tag: "markdown",
            content: "<font color='grey'>*6 Luna xHigh Fast*</font>",
            text_size: "notation",
          },
        ],
      },
    });
  },
);
