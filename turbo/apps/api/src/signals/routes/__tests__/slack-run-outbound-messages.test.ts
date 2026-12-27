import {
  integrationsSlackMessageContract,
  type SendSlackMessageBody,
} from "@okouai/api-contracts/contracts/integrations";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { object, string } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { integrationsSlackMessageRoutes } from "../integrations-slack-message";
import { createBddApi } from "./helpers/api-bdd";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";

const context = testContext();
const orgs = createPublicSlackOrgApi(context);
const slack = createBddIntegrationApi(context);
const runs = createRunsApi(context);
const bdd = createBddApi(context);
const sharedChannel = "C_RELEASE_CHANNEL";
const dmChannel = "D_RECIPIENT";
const recipient = "U_RECIPIENT";
const messageTime = "1710000000.000017";
const threadTime = "1710000000.000012";

interface DestinationOptions {
  readonly stripeTransport?: "http";
  readonly installation?: "connected" | "unconnected" | "missing";
  readonly shared?: boolean;
  readonly readOnly?: boolean;
  readonly guest?: boolean;
  readonly rejectPost?: boolean;
}

async function slackSender(options: DestinationOptions = {}) {
  const owner = await publicChatActor(context, {
    stripeTransport: options.stripeTransport,
  });
  const workspace =
    options.installation === "missing"
      ? null
      : await orgs.installOrg({
          actor: owner.actor,
          withConnection: options.installation !== "unconnected",
        });
  server.use(
    http.get("https://slack.com/api/users.conversations", () => {
      return HttpResponse.json({
        ok: true,
        channels: options.shared === false ? [] : [{ id: sharedChannel }],
      });
    }),
    http.get("https://slack.com/api/users.info", ({ request }) => {
      const id = new URL(request.url).searchParams.get("user");
      return HttpResponse.json({
        ok: true,
        user: {
          id,
          team_id: workspace?.slackWorkspaceId,
          is_restricted: options.guest === true,
          is_ultra_restricted: false,
        },
      });
    }),
    http.get("https://slack.com/api/conversations.info", ({ request }) => {
      const channel = new URL(request.url).searchParams.get("channel");
      return HttpResponse.json({
        ok: true,
        channel: channel?.startsWith("D")
          ? {
              id: channel,
              is_im: true,
              user:
                channel === "D_MY_NOTES" ? workspace?.slackUserId : recipient,
            }
          : {
              id: channel,
              is_channel: true,
              is_read_only: options.readOnly,
              properties: options.guest
                ? { posting_restricted_to: { type: ["regular"] } }
                : {},
            },
      });
    }),
  );
  context.mocks.slack.conversations.open.mockResolvedValue({
    ok: true,
    channel: { id: dmChannel, is_im: true, user: recipient },
  });
  if (options.guest && workspace) {
    context.mocks.slack.users.info.mockResolvedValue({
      ok: true,
      user: {
        id: workspace.slackUserId,
        team_id: workspace.slackWorkspaceId,
        is_restricted: true,
      },
    });
  }
  context.mocks.slack.chat.postMessage.mockImplementation((input: unknown) => {
    if (options.rejectPost) {
      return Promise.reject(
        Object.assign(new Error("Slack channel_not_found"), {
          code: "slack_webapi_platform_error",
          data: { ok: false, error: "channel_not_found" },
        }),
      );
    }
    const post = object({ channel: string() }).parse(input);
    return Promise.resolve({
      ok: true,
      channel: post.channel,
      ts: messageTime,
    });
  });
  const current = await owner.sendChatRun(owner.actor, {
    prompt: "Send the release announcement",
  });
  const execution = await owner.executionInput(current.runId);
  slack.clearSlackCallHistory();
  return {
    owner,
    workspace,
    execution,
    token: okouTokenFromExecution(execution),
  };
}

function send(
  token: string,
  body: SendSlackMessageBody,
  status: 200 | 400 | 401 | 403 | 404,
) {
  return accept(
    setupApp({ context, routes: integrationsSlackMessageRoutes })(
      integrationsSlackMessageContract,
    ).sendMessage({ headers: { authorization: `Bearer ${token}` }, body }),
    [status],
  );
}

async function captureSlackDelivery(blockErrors?: string[]) {
  context.mocks.slack.useRealClient.mockReturnValue(true);
  const { token, workspace } = await slackSender({ stripeTransport: "http" });
  if (!workspace) {
    throw new Error("Expected a connected Slack workspace");
  }
  // Start counting after the OAuth callback has sent its welcome messages.
  const posts: URLSearchParams[] = [];
  server.use(
    http.post("https://slack.com/api/chat.postMessage", async ({ request }) => {
      posts.push(new URLSearchParams(await request.text()));
      if (
        request.headers.get("authorization") !== `Bearer ${workspace.botToken}`
      ) {
        return HttpResponse.json({ ok: false, error: "invalid_auth" });
      }
      if (blockErrors) {
        return HttpResponse.json({
          ok: false,
          error: "invalid_blocks",
          response_metadata: { messages: blockErrors },
        });
      }
      return HttpResponse.json({
        ok: true,
        channel: sharedChannel,
        ts: messageTime,
      });
    }),
  );
  return { token, posts, slackUserId: workspace.slackUserId };
}

async function assertDelivery(
  token: string,
  text: string,
  workspaceToken: string,
) {
  context.mocks.slack.chat.postMessage.mockClear();
  context.mocks.slack.createClient.mockClear();
  const receipt = await send(
    token,
    { channel: sharedChannel, text, threadTs: threadTime },
    200,
  );
  expect(receipt.body).toStrictEqual({
    ok: true,
    ts: messageTime,
    channel: sharedChannel,
  });
  expect(context.mocks.slack.chat.postMessage.mock.calls).toStrictEqual([
    [
      expect.objectContaining({
        channel: sharedChannel,
        text,
        thread_ts: threadTime,
      }),
    ],
  ]);
  const tokens = context.mocks.slack.createClient.mock.calls.map(([key]) => {
    return key;
  });
  expect(
    tokens.filter((key) => {
      return typeof key === "string" && key.startsWith("xoxb-");
    }),
  ).toStrictEqual([workspaceToken]);
  return receipt;
}

async function assertDenied(
  options: DestinationOptions,
  destination: { readonly channel?: string; readonly user?: string },
) {
  const sender = await slackSender(options);
  const refused = await send(
    sender.token,
    { ...destination, text: "Do not post this" },
    404,
  );
  expect(refused.body).toMatchObject({ error: { code: "NOT_FOUND" } });
  expect(context.mocks.slack.chat.postMessage).not.toHaveBeenCalled();
  return refused;
}

test(
  "integrations-slack-message-002 posts through each organization's own Slack workspace",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const first = await slackSender();
    const second = await slackSender();
    if (!first.workspace || !second.workspace) {
      throw new Error("Expected both organizations' Slack installations");
    }
    expect(second.workspace.botToken).not.toBe(first.workspace.botToken);

    await assertDelivery(
      first.token,
      "Workspace A update",
      first.workspace.botToken,
    );
    await assertDelivery(
      second.token,
      "Workspace B update",
      second.workspace.botToken,
    );
    await expect(
      assertDelivery(
        first.token,
        "Workspace A follow-up",
        first.workspace.botToken,
      ),
    ).resolves.toMatchObject({ status: 200 });
  },
);

test(
  "integrations-slack-message-003 keeps an organization without Slack from borrowing another workspace installation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const missing = await slackSender({ installation: "missing" });
    const equipped = await slackSender();
    if (!equipped.workspace) {
      throw new Error("Expected the equipped Slack installation");
    }
    const { botToken } = equipped.workspace;

    await assertDelivery(equipped.token, "First equipped update", botToken);
    context.mocks.slack.chat.postMessage.mockClear();
    context.mocks.slack.createClient.mockClear();
    const refused = await send(
      missing.token,
      {
        channel: "C_OTHER_CHANNEL",
        text: "Borrowed update",
        threadTs: threadTime,
      },
      404,
    );
    expect(refused.body).toMatchObject({ error: { code: "NOT_FOUND" } });
    expect(context.mocks.slack.createClient).not.toHaveBeenCalled();
    expect(context.mocks.slack.chat.postMessage).not.toHaveBeenCalled();
    await expect(
      assertDelivery(equipped.token, "Second equipped update", botToken),
    ).resolves.toMatchObject({ status: 200 });
  },
);

test(
  "integrations-slack-message-001 uses one shared Slack installation for the administrator and a real member",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const admin = await slackSender();
    if (!admin.workspace) {
      throw new Error("Expected the administrator's bound Slack installation");
    }
    const { orgId, slackWorkspaceId, botToken } = admin.workspace;
    const member = bdd.user({ orgId, orgRole: "org:member" });
    const memberRun = publicRunOwner(context, member);
    await bdd.completeOnboarding(member);
    await runs.ensurePersonalSubscriptionModel(member);
    await orgs.connectMember({
      orgId,
      userId: member.userId,
      slackWorkspaceId,
    });
    const fixture = createChatEventsFixture(context);
    const current = await memberRun.run(() => {
      return fixture.sendChatRun(member, { prompt: "Send the member update" });
    });
    const execution = await runs.executionInput(current.runId);
    memberRun.rememberExecution(execution.runId, execution.sandboxToken);
    await assertDelivery(admin.token, "Administrator update", botToken);
    await assertDelivery(
      okouTokenFromExecution(execution),
      "Member update",
      botToken,
    );
    await expect(
      assertDelivery(admin.token, "Next administrator update", botToken),
    ).resolves.toMatchObject({ status: 200 });
  },
);

test(
  "integrations-slack-message-004 denies a Run whose caller has left the workspace",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    const { actor } = sender.owner;
    const webhooks = createWebhookCallbackApi(context);
    context.mocks.stripe.subscriptions.list.mockResolvedValue({ data: [] });
    webhooks.verifyNextClerkWebhook({
      type: "organizationMembership.deleted",
      data: {
        organization: { id: actor.orgId },
        public_user_data: { user_id: actor.userId },
      },
    });
    await webhooks.requestClerkWebhook(
      "{}",
      { "content-type": "application/json" },
      [200],
    );
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [],
    });
    const denied = await send(
      sender.token,
      { channel: sharedChannel, text: "Membership has ended" },
      401,
    );
    expect(denied.body).toStrictEqual({
      error: { code: "UNAUTHORIZED", message: "Not authenticated" },
    });
    expect(context.mocks.slack.chat.postMessage).not.toHaveBeenCalled();
  },
);

test(
  "integrations-slack-message-005 denies a real sandbox credential",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    const denied = await send(
      sender.execution.sandboxToken,
      { channel: sharedChannel, text: "Sandbox-only request" },
      403,
    );
    expect(denied.body).toMatchObject({
      error: {
        message: expect.stringContaining("not available for sandbox tokens"),
      },
    });
    expect(context.mocks.slack.chat.postMessage).not.toHaveBeenCalled();
  },
);

test(
  "integrations-slack-message-006 delivers a threaded message in a shared Slack channel",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    if (!sender.workspace) {
      throw new Error("Expected the caller's Slack workspace");
    }
    await expect(
      assertDelivery(
        sender.token,
        "Hello from the release assistant",
        sender.workspace.botToken,
      ),
    ).resolves.toMatchObject({ status: 200 });
  },
);

test(
  "integrations-slack-message-007 denies channel and private group posts when the member shares neither",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender({ shared: false });
    for (const channel of ["C_OTHER_PRIVATE", "G_OTHER_PRIVATE"]) {
      const denied = await send(
        sender.token,
        { channel, text: "Keep this private" },
        404,
      );
      expect(denied.body).toMatchObject({ error: { code: "NOT_FOUND" } });
    }
    expect(context.mocks.slack.chat.postMessage).not.toHaveBeenCalled();
  },
);

test(
  "integrations-slack-message-008 opens a Slack bot DM to the explicitly named recipient",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    const delivered = await send(
      sender.token,
      { user: recipient, text: "Hello recipient" },
      200,
    );
    expect(delivered.body).toMatchObject({ ok: true, channel: dmChannel });
    expect(
      context.mocks.slack.conversations.open,
    ).toHaveBeenCalledExactlyOnceWith({ users: recipient });
    expect(context.mocks.slack.chat.postMessage).toHaveBeenCalledWith(
      expect.objectContaining({
        channel: dmChannel,
        text: "Hello recipient",
        blocks: expect.arrayContaining([
          expect.objectContaining({
            type: "context",
            elements: [
              expect.objectContaining({
                text: `Triggered by <@${sender.workspace?.slackUserId}>`,
              }),
            ],
          }),
        ]),
      }),
    );
  },
);

test(
  "integrations-slack-message-013 denies posting into a Slack channel marked read-only",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertDenied({ readOnly: true }, { channel: sharedChannel }),
    ).resolves.toMatchObject({ status: 404 });
  },
);

test(
  "integrations-slack-message-018 denies a guest's post where only regular member accounts may write",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertDenied({ guest: true }, { channel: sharedChannel }),
    ).resolves.toMatchObject({ status: 404 });
  },
);

test(
  "integrations-slack-message-022 requires an individual Slack connection for a channel post",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertDenied({ installation: "unconnected" }, { channel: sharedChannel }),
    ).resolves.toMatchObject({ status: 404 });
  },
);

test(
  "integrations-slack-message-023 presents the provider's rejected post to the Run as a Slack error",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender({ rejectPost: true });
    const denied = await send(
      sender.token,
      { channel: sharedChannel, text: "Show the caller the delivery error" },
      400,
    );
    expect(denied.body).toMatchObject({
      error: {
        code: "SLACK_ERROR",
        message: expect.stringContaining("channel_not_found"),
      },
    });
    expect(context.mocks.slack.chat.postMessage).toHaveBeenCalledTimes(1);
  },
);

test(
  "integrations-slack-message-026 preserves text and blocks in a self DM by alias, user ID or channel ID",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    if (!sender.workspace) {
      throw new Error("Expected the owner to have a verified Slack identity");
    }
    const { slackUserId } = sender.workspace;
    context.mocks.slack.conversations.open.mockResolvedValue({
      ok: true,
      channel: { id: "D_MY_NOTES", is_im: true, user: slackUserId },
    });
    const delivered = await send(
      sender.token,
      { user: "me", text: "Hello self" },
      200,
    );
    expect(delivered.body).toMatchObject({ ok: true, channel: "D_MY_NOTES" });
    expect(
      context.mocks.slack.conversations.open,
    ).toHaveBeenCalledExactlyOnceWith({ users: slackUserId });
    expect(context.mocks.slack.chat.postMessage).toHaveBeenCalledWith(
      expect.objectContaining({
        channel: "D_MY_NOTES",
        text: "Hello self",
        blocks: undefined,
      }),
    );

    const blocks = [
      { type: "section", text: { type: "mrkdwn", text: "Notes" } },
    ];
    for (const target of [{ user: slackUserId }, { channel: "D_MY_NOTES" }]) {
      await send(sender.token, { ...target, blocks }, 200);
      expect(context.mocks.slack.chat.postMessage).toHaveBeenLastCalledWith(
        expect.objectContaining({ channel: "D_MY_NOTES", blocks }),
      );
    }
  },
);

test(
  "integrations-slack-message-027 denies the me alias without a verified Slack connection",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const denied = await assertDenied(
      { installation: "unconnected" },
      { user: "me" },
    );
    expect(denied.body).toMatchObject({
      error: { message: expect.stringContaining("No Slack connection found") },
    });
  },
);

test(
  "integrations-slack-message-028 a release message identifies the connected member who started the Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const sender = await slackSender();
    if (!sender.workspace) {
      throw new Error("Expected the triggering member's Slack identity");
    }
    const delivered = await send(
      sender.token,
      { channel: sharedChannel, text: "Hello" },
      200,
    );
    expect(delivered.body).toMatchObject({ ok: true });
    expect(context.mocks.slack.chat.postMessage).toHaveBeenCalledWith(
      expect.objectContaining({
        channel: sharedChannel,
        blocks: [
          { type: "section", text: { type: "mrkdwn", text: "Hello" } },
          { type: "divider" },
          {
            type: "context",
            elements: [
              expect.objectContaining({
                text: `Triggered by <@${sender.workspace.slackUserId}>`,
              }),
            ],
          },
        ],
      }),
    );
  },
);

test.each([
  {
    name: "the exact section limit",
    parts: ["x".repeat(3000)],
  },
  {
    name: "a report with a link and a mention after a line break",
    parts: [
      "A".repeat(2990) + "\n",
      "<https://example.org/report|Report> <@U_REVIEWER>",
    ],
  },
  {
    name: "independent links containing underscores on a long line",
    parts: [
      "<https://example.org/run_1|First> " + "a".repeat(2960) + " ",
      "<https://example.org/run_2|Second>",
    ],
  },
  {
    name: "a single line with a compound emoji and a fenced code sample",
    parts: [
      "a".repeat(2999),
      "👩🏽‍💻" + "b".repeat(2980),
      "```\nfirst line\nsecond line\n```",
    ],
  },
])(
  "delivers $name in one attributed thread reply",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ parts }) => {
    const { token, posts, slackUserId } = await captureSlackDelivery();
    const text = parts.join("");
    const result = await send(
      token,
      { channel: sharedChannel, text, threadTs: threadTime },
      200,
    );
    expect(result.body).toStrictEqual({
      ok: true,
      channel: sharedChannel,
      ts: messageTime,
    });
    expect(posts).toHaveLength(1);
    const [post] = posts;
    expect(post?.get("text")).toBe(text);
    expect(post?.get("channel")).toBe(sharedChannel);
    expect(post?.get("thread_ts")).toBe(threadTime);
    expect(JSON.parse(string().parse(post?.get("blocks")))).toStrictEqual([
      ...parts.map((part) => {
        return { type: "section", text: { type: "mrkdwn", text: part } };
      }),
      { type: "divider" },
      {
        type: "context",
        elements: [{ type: "mrkdwn", text: `Triggered by <@${slackUserId}>` }],
      },
    ]);
  },
);

test(
  "rejects a section that cannot be split safely before posting to Slack",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { token, posts } = await captureSlackDelivery();
    const text = "<https://example.org/" + "a".repeat(3000) + "|Details>";
    const denied = await send(token, { channel: sharedChannel, text }, 400);
    expect(denied.body).toMatchObject({
      error: { code: "SLACK_ERROR", message: expect.stringContaining("3000") },
    });
    expect(posts).toHaveLength(0);
  },
);

test(
  "keeps custom sections unchanged and accounts for attribution in the Slack block limit",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { token, posts } = await captureSlackDelivery();
    const blocks = Array.from({ length: 48 }, (_, index) => {
      return {
        type: "section",
        block_id: `entry-${index}`,
        text: {
          type: "plain_text",
          text: index === 0 ? "x".repeat(3000) : `Entry ${index}`,
        },
      };
    });
    const text = "summary";
    await send(token, { channel: sharedChannel, text, blocks }, 200);
    const denied = await send(
      token,
      {
        channel: sharedChannel,
        text,
        blocks: [...blocks, { type: "divider" }],
      },
      400,
    );
    expect(denied.body).toMatchObject({
      error: { message: expect.stringContaining("48") },
    });
    expect(posts).toHaveLength(1);
    expect(JSON.parse(string().parse(posts[0]?.get("blocks")))).toStrictEqual([
      ...blocks,
      { type: "divider" },
      expect.objectContaining({ type: "context" }),
    ]);
  },
);

test(
  "reports oversized custom text without posting or rewriting the caller's layout",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { token, posts } = await captureSlackDelivery();
    const section = await send(
      token,
      {
        channel: sharedChannel,
        blocks: [
          { type: "divider" },
          { type: "section", text: { type: "mrkdwn", text: "x".repeat(3001) } },
        ],
      },
      400,
    );
    expect(section.body).toMatchObject({
      error: { message: expect.stringContaining("blocks[1].text.text") },
    });
    const markdown = await send(
      token,
      {
        channel: sharedChannel,
        blocks: [
          { type: "markdown", text: "x".repeat(6000) },
          { type: "markdown", text: "y".repeat(6001) },
        ],
      },
      400,
    );
    expect(markdown.body).toMatchObject({
      error: { message: expect.stringContaining("12000") },
    });
    expect(posts).toHaveLength(0);
  },
);

test(
  "returns only the field and threshold from Slack's block length diagnostics",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { token, posts } = await captureSlackDelivery([
      "[ERROR] invalid value containing private data",
      "[ERROR] must be less than 151 characters [json-pointer:/blocks/0/text/text]",
    ]);
    const denied = await send(
      token,
      {
        channel: sharedChannel,
        text: "Heading",
        blocks: [
          {
            type: "header",
            text: { type: "plain_text", text: "h".repeat(151) },
          },
        ],
      },
      400,
    );
    expect(denied.body).toStrictEqual({
      error: {
        code: "SLACK_ERROR",
        message:
          "Slack API error: invalid_blocks (/blocks/0/text/text must be less than 151 characters)",
      },
    });
    expect(posts).toHaveLength(1);
  },
);
