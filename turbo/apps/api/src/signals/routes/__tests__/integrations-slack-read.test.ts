import { integrationsSlackReadContract } from "@okouai/api-contracts/contracts/integrations-slack-read";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { setupApp } from "../../../__tests__/test-helpers";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsSlackReadRoutes } from "../integrations-slack-read";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import {
  createPublicSlackOrgApi,
  uniqueSlackUserId,
} from "./helpers/slack-public-install";

const context = testContext();
const bdd = createBddApi(context);
const integrations = createBddIntegrationApi(context);
const routeMocks = createRouteMocks(context);
const slackRead = setupApp({ context, routes: integrationsSlackReadRoutes })(
  integrationsSlackReadContract,
);

const NOT_CONNECTED_ERROR = Object.freeze({
  error: Object.freeze({
    code: "NOT_FOUND",
    message:
      "Your Slack account is not connected to this organization. Connect it from Settings > Slack before reading conversations.",
  }),
});

function signIn(actor: ApiTestUser): { authorization: string } {
  routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { authorization: "Bearer clerk-session" };
}

function expectedGeneralChannel(teamId: string) {
  return {
    channels: [
      {
        id: "C001",
        name: "general",
        isPrivate: false,
        isMember: true,
        channelUrl: `https://slack.com/app_redirect?team=${teamId}&channel=C001`,
      },
    ],
    nextCursor: null,
  };
}

interface SlackListCall {
  readonly authorization: string | null;
  readonly user: string | null;
}

function mockSharedGeneralChannel(): SlackListCall[] {
  const calls: SlackListCall[] = [];
  server.use(
    http.get("https://slack.com/api/users.conversations", ({ request }) => {
      calls.push({
        authorization: request.headers.get("authorization"),
        user: new URL(request.url).searchParams.get("user"),
      });
      return HttpResponse.json({
        ok: true,
        channels: [{ id: "C001", name: "general", is_private: false }],
        response_metadata: { next_cursor: "" },
      });
    }),
  );
  return calls;
}

async function installConnectedOrg() {
  const actor = bdd.user({ orgRole: "org:admin" });
  const orgId = actor.orgId;
  if (!orgId) {
    throw new Error("Expected admin actor to have an orgId");
  }
  const slackUserId = uniqueSlackUserId();
  const { teamId } = await integrations.installSlackWorkspace(actor, {
    installerSlackUserId: slackUserId,
  });
  return {
    actor,
    orgId,
    slackWorkspaceId: teamId,
    slackUserId,
    botToken: `xoxb-bdd-${teamId}`,
  };
}

describe("Slack bot channel discovery and history", () => {
  it("integrations-slack-read-001 (1/4) rejects a user whose organization has no Slack installation", async () => {
    const uninstalledUser = bdd.user({ orgRole: "org:admin" });
    const slackCalls = mockSharedGeneralChannel();

    const uninstalledRead = await accept(
      slackRead.listChannels({
        headers: signIn(uninstalledUser),
        query: { limit: 10 },
      }),
      [404],
    );
    expect(uninstalledRead.body).toStrictEqual(NOT_CONNECTED_ERROR);
    expect(slackCalls).toStrictEqual([]);
  });

  it("integrations-slack-read-001 (2/4) returns workspace A channels for admin A and rejects an unconnected member", async () => {
    integrations.configureSlackAppMocks();
    const orgA = await installConnectedOrg();
    const memberA = bdd.user({ orgId: orgA.orgId, orgRole: "org:member" });
    await flushApiTasksForTest();
    const slackCalls = mockSharedGeneralChannel();

    const adminAFirst = await accept(
      slackRead.listChannels({
        headers: signIn(orgA.actor),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(adminAFirst.body).toStrictEqual(
      expectedGeneralChannel(orgA.slackWorkspaceId),
    );

    const unconnectedMember = await accept(
      slackRead.listChannels({
        headers: signIn(memberA),
        query: { limit: 10 },
      }),
      [404],
    );
    expect(unconnectedMember.body).toStrictEqual(NOT_CONNECTED_ERROR);

    expect(slackCalls).toStrictEqual([
      { authorization: `Bearer ${orgA.botToken}`, user: orgA.slackUserId },
    ]);
  });

  it("integrations-slack-read-001 (3/4) scopes workspace A reads for the newly connected member and back to admin A", async () => {
    integrations.configureSlackAppMocks();
    const orgA = await installConnectedOrg();
    const memberA = bdd.user({ orgId: orgA.orgId, orgRole: "org:member" });
    const memberSlackUserId = uniqueSlackUserId();
    await integrations.connectSlackUser(memberA, {
      workspaceId: orgA.slackWorkspaceId,
      slackUserId: memberSlackUserId,
    });
    await flushApiTasksForTest();
    const slackCalls = mockSharedGeneralChannel();

    const connectedMember = await accept(
      slackRead.listChannels({
        headers: signIn(memberA),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(connectedMember.body).toStrictEqual(
      expectedGeneralChannel(orgA.slackWorkspaceId),
    );

    const adminAAgain = await accept(
      slackRead.listChannels({
        headers: signIn(orgA.actor),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(adminAAgain.body).toStrictEqual(
      expectedGeneralChannel(orgA.slackWorkspaceId),
    );

    expect(slackCalls).toStrictEqual([
      { authorization: `Bearer ${orgA.botToken}`, user: memberSlackUserId },
      { authorization: `Bearer ${orgA.botToken}`, user: orgA.slackUserId },
    ]);
  });

  it("integrations-slack-read-001 (4/4) isolates successive reads between workspace A and workspace B", async () => {
    integrations.configureSlackAppMocks();
    const orgA = await installConnectedOrg();
    const orgB = await installConnectedOrg();
    await flushApiTasksForTest();
    const slackCalls = mockSharedGeneralChannel();

    const adminAFirst = await accept(
      slackRead.listChannels({
        headers: signIn(orgA.actor),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(adminAFirst.body).toStrictEqual(
      expectedGeneralChannel(orgA.slackWorkspaceId),
    );

    const adminBRead = await accept(
      slackRead.listChannels({
        headers: signIn(orgB.actor),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(adminBRead.body).toStrictEqual(
      expectedGeneralChannel(orgB.slackWorkspaceId),
    );

    const adminAAgain = await accept(
      slackRead.listChannels({
        headers: signIn(orgA.actor),
        query: { limit: 10 },
      }),
      [200],
    );
    expect(adminAAgain.body).toStrictEqual(
      expectedGeneralChannel(orgA.slackWorkspaceId),
    );

    expect(slackCalls).toStrictEqual([
      { authorization: `Bearer ${orgA.botToken}`, user: orgA.slackUserId },
      { authorization: `Bearer ${orgB.botToken}`, user: orgB.slackUserId },
      { authorization: `Bearer ${orgA.botToken}`, user: orgA.slackUserId },
    ]);
  });
});

const runCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});

async function slackMemberRun() {
  context.mocks.slack.chat.postMessage.mockResolvedValue({
    ok: true,
    channel: "D-CONNECTED",
    ts: "1.0",
  });
  const org = await createPublicSlackOrgApi(context).installOrg({
    withConnection: true,
  });
  await flushApiTasksForTest();
  const token = await runCredentials.okouToken(org.actor);
  return { ...org, headers: { authorization: `Bearer ${token}` } };
}

function providerPage(
  method:
    "users.conversations" | "conversations.history" | "conversations.replies",
  response: (query: URLSearchParams) => Response,
) {
  const calls: {
    authorization: string | null;
    query: Record<string, string>;
  }[] = [];
  server.use(
    http.get(`https://slack.com/api/${method}`, ({ request }) => {
      const query = new URL(request.url).searchParams;
      calls.push({
        authorization: request.headers.get("authorization"),
        query: Object.fromEntries(query),
      });
      return response(query);
    }),
  );
  return calls;
}

function sharedConversation(channel: string) {
  return providerPage("users.conversations", () => {
    return HttpResponse.json({ ok: true, channels: [{ id: channel }] });
  });
}

function membershipQuery(user: string, channel: string) {
  return {
    user,
    limit: "200",
    types: channel.startsWith("D") ? "im" : "public_channel,private_channel",
  };
}

function slackChannelUrl(workspaceId: string, channel: string) {
  return `https://slack.com/app_redirect?team=${workspaceId}&channel=${channel}`;
}

function parentMessage() {
  return {
    type: "message",
    ts: "1750000000.000001",
    text: "Publish the report",
    user: "UAUTHOR",
  };
}

function slackError(code: string) {
  return HttpResponse.json({ ok: false, error: code });
}

async function readHistoryPage(channel: string) {
  const { headers, slackUserId, slackWorkspaceId, botToken } =
    await slackMemberRun();
  const membership = sharedConversation(channel);
  const messages = [
    {
      ...parentMessage(),
      reply_count: 1,
      files: [{ id: "FREPORT", name: "report.csv" }],
    },
  ];
  const calls = providerPage("conversations.history", () => {
    return HttpResponse.json({
      ok: true,
      messages,
      has_more: true,
      response_metadata: { next_cursor: "next+page=" },
    });
  });
  const query = {
    channel,
    limit: 15,
    oldest: "1750000000.000000",
    latest: "1750000001.000000",
    cursor: "previous+page=",
  };
  const response = await accept(slackRead.history({ headers, query }), [200]);

  expect(membership).toStrictEqual([
    {
      authorization: `Bearer ${botToken}`,
      query: membershipQuery(slackUserId, channel),
    },
  ]);
  expect(calls).toStrictEqual([
    {
      authorization: `Bearer ${botToken}`,
      query: { ...query, limit: "15" },
    },
  ]);
  return {
    actual: response.body,
    expected: {
      channel,
      channelUrl: slackChannelUrl(slackWorkspaceId, channel),
      messages,
      hasMore: true,
      nextCursor: "next+page=",
    },
  };
}

async function readReplyPages(channel: string) {
  const { headers, slackUserId, slackWorkspaceId, botToken } =
    await slackMemberRun();
  const memberships = sharedConversation(channel);
  const parent = parentMessage();
  const reply = {
    type: "message",
    ts: "1750000001.000001",
    thread_ts: parent.ts,
    text: "Attached",
    blocks: [
      { type: "section", text: { type: "plain_text", text: "Latest report" } },
    ],
    files: [{ id: "FREPLY", name: "reply.csv" }],
  };
  const cursor = "next+page=";
  const replies = providerPage("conversations.replies", (query) => {
    return HttpResponse.json(
      query.has("cursor")
        ? { ok: true, messages: [reply] }
        : {
            ok: true,
            messages: [parent],
            has_more: false,
            response_metadata: { next_cursor: cursor },
          },
    );
  });
  const query = { channel, thread: parent.ts, limit: 1 };
  const first = await accept(slackRead.replies({ headers, query }), [200]);
  const next = first.body.nextCursor;
  if (!next) {
    throw new Error("Expected the app to preserve the reply cursor");
  }
  const second = await accept(
    slackRead.replies({ headers, query: { ...query, cursor: next } }),
    [200],
  );
  const providerQuery = { channel, ts: parent.ts, limit: "1" };
  expect(memberships).toStrictEqual([
    {
      authorization: `Bearer ${botToken}`,
      query: membershipQuery(slackUserId, channel),
    },
    {
      authorization: `Bearer ${botToken}`,
      query: membershipQuery(slackUserId, channel),
    },
  ]);
  expect(replies).toStrictEqual([
    { authorization: `Bearer ${botToken}`, query: providerQuery },
    {
      authorization: `Bearer ${botToken}`,
      query: { ...providerQuery, cursor },
    },
  ]);

  const page = {
    channel,
    channelUrl: slackChannelUrl(slackWorkspaceId, channel),
    thread: parent.ts,
  };
  return {
    actual: [first.body, second.body],
    expected: [
      { ...page, messages: [parent], hasMore: true, nextCursor: cursor },
      { ...page, messages: [reply], hasMore: false, nextCursor: null },
    ],
  };
}

async function deniedReplies(channel: string) {
  const { headers, slackUserId, botToken } = await slackMemberRun();
  const members = providerPage("users.conversations", (query) => {
    return HttpResponse.json({
      ok: true,
      channels: [{ id: "CSHARED" }],
      response_metadata: { next_cursor: query.has("cursor") ? "" : "page-2" },
    });
  });
  const replies = providerPage("conversations.replies", () => {
    return HttpResponse.json({ ok: true, messages: [] });
  });
  const result = await accept(
    slackRead.replies({
      headers,
      query: { channel, thread: parentMessage().ts, limit: 15 },
    }),
    [404],
  );
  expect(members).toStrictEqual([
    {
      authorization: `Bearer ${botToken}`,
      query: membershipQuery(slackUserId, channel),
    },
    {
      authorization: `Bearer ${botToken}`,
      query: { ...membershipQuery(slackUserId, channel), cursor: "page-2" },
    },
  ]);
  expect(replies).toStrictEqual([]);
  return result.body.error;
}

describe("Slack reads with a Run credential", () => {
  it(
    "integrations-slack-read-002 lists shared public and private channels with their returned cursor",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, slackWorkspaceId, slackUserId, botToken } =
        await slackMemberRun();
      const calls = providerPage("users.conversations", () => {
        return HttpResponse.json({
          ok: true,
          channels: [
            { id: "C123", name: "general", is_private: false },
            { id: "C456", name: "private", is_private: true },
          ],
          response_metadata: { next_cursor: "next-page" },
        });
      });
      const response = await accept(
        slackRead.listChannels({
          headers,
          query: { limit: 20, cursor: "previous-page" },
        }),
        [200],
      );

      expect(response.body).toStrictEqual({
        channels: [
          {
            id: "C123",
            name: "general",
            isPrivate: false,
            isMember: true,
            channelUrl: slackChannelUrl(slackWorkspaceId, "C123"),
          },
          {
            id: "C456",
            name: "private",
            isPrivate: true,
            isMember: true,
            channelUrl: slackChannelUrl(slackWorkspaceId, "C456"),
          },
        ],
        nextCursor: "next-page",
      });
      expect(calls).toStrictEqual([
        {
          authorization: `Bearer ${botToken}`,
          query: {
            user: slackUserId,
            limit: "20",
            cursor: "previous-page",
            types: "public_channel,private_channel",
            exclude_archived: "true",
          },
        },
      ]);
    },
  );

  it(
    "integrations-slack-read-007 follows a second membership page before reading history",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, slackUserId, botToken } = await slackMemberRun();
      const members = providerPage("users.conversations", (params) => {
        const second = params.has("cursor");
        return HttpResponse.json({
          ok: true,
          channels: [{ id: second ? "CTARGET" : "COTHER" }],
          response_metadata: { next_cursor: second ? "" : "membership-page-2" },
        });
      });
      providerPage("conversations.history", () => {
        return HttpResponse.json({ ok: true, messages: [] });
      });
      const outcome = await accept(
        slackRead.history({
          headers,
          query: { channel: "CTARGET", limit: 15 },
        }),
        [200],
      );

      expect(outcome.body).toMatchObject({
        channel: "CTARGET",
        messages: [],
        hasMore: false,
        nextCursor: null,
      });
      expect(members).toStrictEqual([
        {
          authorization: `Bearer ${botToken}`,
          query: membershipQuery(slackUserId, "CTARGET"),
        },
        {
          authorization: `Bearer ${botToken}`,
          query: {
            ...membershipQuery(slackUserId, "CTARGET"),
            cursor: "membership-page-2",
          },
        },
      ]);
    },
  );

  it(
    "integrations-slack-read-008 rejects an unshared DM before asking Slack for its history",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      providerPage("users.conversations", () => {
        return HttpResponse.json({ ok: true, channels: [] });
      });
      const history = providerPage("conversations.history", () => {
        return HttpResponse.json({ ok: true, messages: [] });
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "DOTHER", limit: 15 } }),
        [404],
      );

      expect(response.body.error).toStrictEqual({
        code: "NOT_FOUND",
        message:
          "This Slack conversation does not exist or is not shared by your connected Slack account and Okou.",
      });
      expect(history).toStrictEqual([]);
    },
  );

  it(
    "integrations-slack-read-009 returns a channel link and invitation guidance if the bot has left",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, slackWorkspaceId } = await slackMemberRun();
      sharedConversation("C123");
      providerPage("conversations.history", () => {
        return slackError("not_in_channel");
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "C123", limit: 15 } }),
        [403],
      );

      expect(response.body.error).toMatchObject({
        code: "BOT_NOT_IN_CHANNEL",
        channelUrl: slackChannelUrl(slackWorkspaceId, "C123"),
      });
      expect(response.body.error.message).toContain("Agents & apps");
      expect(response.body.error.message).toContain("then retry");
    },
  );

  it(
    "integrations-slack-read-010 reports an inaccessible channel without disclosing that it exists",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      sharedConversation("C123");
      providerPage("conversations.history", () => {
        return slackError("channel_not_found");
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "C123", limit: 15 } }),
        [404],
      );

      expect(response.body.error).toMatchObject({
        code: "SLACK_CHANNEL_NOT_FOUND",
        message: expect.stringContaining("does not exist or is not accessible"),
      });
    },
  );

  it(
    "integrations-slack-read-011 returns a DM-specific access error without channel invitations",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      sharedConversation("D123");
      providerPage("conversations.history", () => {
        return slackError("not_in_channel");
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "D123", limit: 15 } }),
        [404],
      );

      expect(response.body.error.message).toContain(
        "Only direct messages involving Okou",
      );
      expect(response.body.error.message).not.toContain("Agents & apps");
      expect(response.body.error).not.toHaveProperty("channelUrl");
    },
  );

  it(
    "integrations-slack-read-013 reports a missing Slack scope during the shared DM check",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      providerPage("users.conversations", () => {
        return HttpResponse.json({
          ok: false,
          error: "missing_scope",
          needed: "im:read",
        });
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "D123", limit: 15 } }),
        [403],
      );

      expect(response.body.error).toMatchObject({
        code: "SLACK_MISSING_SCOPE",
        message: expect.stringContaining("update the Okou app installation"),
      });
    },
  );

  it("returns 502 without retrying or reading history when the membership connection resets", async () => {
    const { headers } = await slackMemberRun();
    const membership = providerPage("users.conversations", () => {
      // MSW clones the response before using it as the fetch TypeError's cause.
      return Object.assign(HttpResponse.error(), {
        clone() {
          return Object.assign(HttpResponse.error(), { code: "ECONNRESET" });
        },
      });
    });
    const history = providerPage("conversations.history", () => {
      return HttpResponse.json({ ok: true, messages: [] });
    });

    const response = await accept(
      slackRead.history({ headers, query: { channel: "C123", limit: 15 } }),
      [502],
    );

    expect(response.body.error).toStrictEqual({
      code: "SLACK_UNAVAILABLE",
      message: "Slack is temporarily unavailable. Try again later.",
    });
    expect(membership).toHaveLength(1);
    expect(history).toStrictEqual([]);
  });

  it(
    "integrations-slack-read-014 returns Slack's Retry-After without retrying the history request",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      sharedConversation("C123");
      const calls = providerPage("conversations.history", () => {
        return new HttpResponse(null, {
          status: 429,
          headers: { "Retry-After": "60" },
        });
      });
      const response = await accept(
        slackRead.history({ headers, query: { channel: "C123", limit: 15 } }),
        [429],
      );

      expect(response.headers.get("Retry-After")).toBe("60");
      expect(response.body.error).toMatchObject({
        code: "SLACK_RATE_LIMITED",
        retryAfterSeconds: 60,
      });
      expect(calls).toHaveLength(1);
    },
  );

  it(
    "integrations-slack-read-015 cannot borrow a different workspace's Slack installation",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const foreign = bdd.user({ orgRole: "org:admin" });
      const token = await runCredentials.okouToken(foreign);
      integrations.configureSlackAppMocks();
      await installConnectedOrg();
      await flushApiTasksForTest();

      const result = await accept(
        slackRead.history({
          headers: { authorization: `Bearer ${token}` },
          query: { channel: "C123", limit: 15 },
        }),
        [404],
      );
      expect(result.body).toStrictEqual(NOT_CONNECTED_ERROR);
    },
  );

  it(
    "integrations-slack-read-020 returns just the parent for a thread with no replies",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers, slackWorkspaceId } = await slackMemberRun();
      sharedConversation("C123");
      const parent = parentMessage();
      providerPage("conversations.replies", () => {
        return HttpResponse.json({ ok: true, messages: [parent] });
      });
      const result = await accept(
        slackRead.replies({
          headers,
          query: { channel: "C123", thread: parent.ts, limit: 15 },
        }),
        [200],
      );

      expect(result.body).toStrictEqual({
        channel: "C123",
        channelUrl: slackChannelUrl(slackWorkspaceId, "C123"),
        thread: parent.ts,
        messages: [parent],
        hasMore: false,
        nextCursor: null,
      });
    },
  );

  it(
    "integrations-slack-read-004 forwards the history bounds and opaque cursor for a shared public channel",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actual, expected } = await readHistoryPage("C123");
      expect(actual).toStrictEqual(expected);
    },
  );

  it(
    "integrations-slack-read-005 forwards the history bounds and opaque cursor for a shared private channel",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actual, expected } = await readHistoryPage("G123");
      expect(actual).toStrictEqual(expected);
    },
  );

  it(
    "integrations-slack-read-006 checks direct-message membership before reading history with the bot",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actual, expected } = await readHistoryPage("D123");
      expect(actual).toStrictEqual(expected);
    },
  );

  it(
    "integrations-slack-read-016 preserves parent and reply payloads across shared channel pages",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actual, expected } = await readReplyPages("C123");
      expect(actual).toStrictEqual(expected);
    },
  );

  it(
    "integrations-slack-read-018 preserves parent and reply payloads across shared DM pages",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actual, expected } = await readReplyPages("D123");
      expect(actual).toStrictEqual(expected);
    },
  );

  it(
    "integrations-slack-read-021 rejects replies in an unshared channel after checking all membership pages",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(deniedReplies("COTHER")).resolves.toMatchObject({
        code: "NOT_FOUND",
        message: expect.stringContaining("does not exist or is not shared"),
      });
    },
  );

  it(
    "integrations-slack-read-022 rejects replies from a different Slack user’s direct message",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(deniedReplies("DOTHER")).resolves.toMatchObject({
        code: "NOT_FOUND",
        message: expect.stringContaining("does not exist or is not shared"),
      });
    },
  );

  it(
    "integrations-slack-read-023 rejects replies from an unshared group direct message",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(deniedReplies("GMPIM")).resolves.toMatchObject({
        code: "NOT_FOUND",
        message: expect.stringContaining("does not exist or is not shared"),
      });
    },
  );

  it(
    "integrations-slack-read-027 maps Slack thread_not_found to SLACK_THREAD_NOT_FOUND",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      sharedConversation("C123");
      providerPage("conversations.replies", () => {
        return slackError("thread_not_found");
      });
      const result = await accept(
        slackRead.replies({
          headers,
          query: { channel: "C123", thread: parentMessage().ts, limit: 15 },
        }),
        [404],
      );

      expect(result.body.error.code).toBe("SLACK_THREAD_NOT_FOUND");
    },
  );

  it(
    "integrations-slack-read-028 maps Slack invalid_ts to BAD_REQUEST",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { headers } = await slackMemberRun();
      sharedConversation("C123");
      providerPage("conversations.replies", () => {
        return slackError("invalid_ts");
      });
      const result = await accept(
        slackRead.replies({
          headers,
          query: { channel: "C123", thread: parentMessage().ts, limit: 15 },
        }),
        [400],
      );

      expect(result.body.error.code).toBe("BAD_REQUEST");
    },
  );
});
