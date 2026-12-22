import { randomUUID } from "node:crypto";
import {
  chatThreadsContract,
  type ChatEvent,
} from "@okouai/api-contracts/contracts/chat-threads";
import { integrationsDiscordContract } from "@okouai/api-contracts/contracts/integrations-discord";
import { integrationsDiscordMessageContract } from "@okouai/api-contracts/contracts/integrations-discord-message";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { integrationsDiscordRoutes } from "../integrations-discord";
import { integrationsDiscordMessageRoutes } from "../integrations-discord-message";
import {
  createAuthOrgBddApi,
  type ApiTestUser,
} from "./helpers/api-bdd-auth-org";
import {
  createChatFilesBddApi,
  threadEventCursor,
} from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import {
  configureDiscordApp,
  createPublicDiscordBinding,
  mockDiscordMemberships,
  uniqueDiscordSnowflake,
} from "./helpers/discord";
import {
  DISCORD_TEST_APPLICATION_ID,
  DISCORD_TEST_GATEWAY_SECRET,
  discordChatThreads,
  discordMessageForTest,
  mockDiscordProvider,
  postDiscordGatewayEnvelope,
  postDiscordMessage,
  setupConnectedDiscordActor,
  type ConnectedDiscordActor,
} from "./helpers/discord-fixture";

const context = testContext();

/** Discord permission bits, as documented for the Discord API bitfield. */
const DiscordPermission = Object.freeze({
  Administrator: 1n << 3n,
  ViewChannel: 1n << 10n,
  SendMessages: 1n << 11n,
  ReadMessageHistory: 1n << 16n,
  CreatePublicThreads: 1n << 35n,
  ManageThreads: 1n << 34n,
  SendMessagesInThreads: 1n << 38n,
});

const DISCORD_API = "https://discord.com/api/v10";
const MESSAGE_ACCESS =
  DiscordPermission.ViewChannel |
  DiscordPermission.SendMessages |
  DiscordPermission.ReadMessageHistory;
const PROCESSING_FAILURE =
  "I couldn't process this Discord message. Please send it again.";

/** Gateway identity only: the sender has no Okou account. */
function configureUnboundGateway() {
  configureDiscordApp();
  mockEnv("DISCORD_APPLICATION_ID", DISCORD_TEST_APPLICATION_ID);
  mockEnv("DISCORD_GATEWAY_SECRET", DISCORD_TEST_GATEWAY_SECRET);
}

/** A provisioned workspace member with a verified Discord account link. */
async function connectedMember() {
  configureUnboundGateway();
  const authOrg = createAuthOrgBddApi(context);
  const workspace = {
    userId: `user_discord_${randomUUID()}`,
    orgId: `org_discord_${randomUUID()}`,
    orgRole: "org:admin",
  } as const;
  const actor = authOrg.user(workspace);
  await authOrg.provisionWorkspace(actor);
  mockDiscordMemberships(context, [workspace]);
  const binding = await createPublicDiscordBinding(context, {
    ...workspace,
    flow: "install",
    botUserId: DISCORD_TEST_APPLICATION_ID,
  });
  return {
    ...binding,
    sinceSetupSeqId: await threadEventCursor(context, actor),
  };
}

/** Every Chat Event the member can read in threads created since setup. */
async function threadEventText(member: {
  userId: string;
  orgId: string;
  sinceSetupSeqId?: number;
}) {
  const threads = await discordChatThreads(context, member);
  const events = [];
  for (const thread of threads) {
    createRouteMocks(context).clerk.session(member.userId, member.orgId);
    events.push(
      ...(await readProjectedChatEvents(context, {
        threadId: thread.id,
        headers: { authorization: "Bearer clerk-session" },
      })),
    );
  }
  return JSON.stringify(events);
}

/** A guild mention of the bot written by `authorId`. */
function guildMention(
  actor: { guildId: string; discordUserId: string; botUserId: string },
  channelId: string,
  authorId: string,
) {
  return {
    ...discordMessageForTest(actor, {
      channelId,
      content: `<@${actor.botUserId}> please help`,
    }),
    author: { id: authorId, username: `member-${authorId}` },
  };
}

/**
 * Gives the sender and the bot their own guild roles, replacing the default
 * provider roles so each party's permissions are explicit.
 */
function useGuildRoles(
  actor: { guildId: string; discordUserId: string; botUserId: string },
  permissions: {
    readonly everyone: bigint;
    readonly sender: bigint;
    readonly bot: bigint;
  },
) {
  const senderRoleId = uniqueDiscordSnowflake();
  const botRoleId = uniqueDiscordSnowflake();
  server.use(
    http.get(`${DISCORD_API}/guilds/${actor.guildId}/roles`, () => {
      return HttpResponse.json([
        {
          id: actor.guildId,
          name: "@everyone",
          permissions: permissions.everyone.toString(),
        },
        {
          id: senderRoleId,
          name: "Member",
          permissions: permissions.sender.toString(),
        },
        {
          id: botRoleId,
          name: "Okou bot",
          permissions: permissions.bot.toString(),
        },
      ]);
    }),
    http.get(
      `${DISCORD_API}/guilds/${actor.guildId}/members/:userId`,
      ({ params }) => {
        const userId = String(params.userId);
        const isBot = userId === actor.botUserId;
        return HttpResponse.json({
          user: { id: userId, username: isBot ? "Okou" : "member", bot: isBot },
          roles: isBot ? [botRoleId] : [senderRoleId],
        });
      },
    ),
  );
  return { senderRoleId, botRoleId };
}

type DiscordProvider = ReturnType<typeof mockDiscordProvider>;

/** Asserts the setup notices sent for two unconnected senders. */
function expectSetupNotices(
  provider: DiscordProvider,
  guildId: string,
  notices: readonly { authorId: string; messageId: string }[],
) {
  expect(provider.sentMessages).toHaveLength(notices.length);
  for (const [index, notice] of notices.entries()) {
    const sent = provider.sentMessages[index];
    expect(sent?.channel_id).toBe(provider.guildChannelId);
    expect(sent?.message_reference?.message_id).toBe(notice.messageId);
    expect(sent?.content).toContain(`<@${notice.authorId}>`);
    expect(sent?.content).toContain("Please connect your account");
    const link = sent?.components?.[0]?.components[0]?.url;
    expect(link).toBeTruthy();
    expect(new URL(link ?? "").searchParams.get("guild_id")).toBe(guildId);
    expect(sent?.allowed_mentions).toStrictEqual({
      parse: [],
      replied_user: false,
    });
  }
  // Only the source channel and the DM exist: no Discord thread was created.
  expect(provider.channels.size).toBe(2);
}

/** Delivers the first mention, its replay and a second sender's mention. */
async function deliverUnconnectedMentions(
  actor: { guildId: string; discordUserId: string; botUserId: string },
  provider: DiscordProvider,
) {
  const firstSender = uniqueDiscordSnowflake();
  const secondSender = uniqueDiscordSnowflake();
  const first = guildMention(actor, provider.guildChannelId, firstSender);
  const firstResponse = await postDiscordMessage(context, first);
  await flushWaitUntilForTest();
  const replay = await postDiscordMessage(
    context,
    first,
    `MESSAGE_CREATE:${first.id}:replay`,
  );
  await flushWaitUntilForTest();
  const second = guildMention(actor, provider.guildChannelId, secondSender);
  await postDiscordMessage(context, second);
  await flushWaitUntilForTest();
  return {
    firstResponse: firstResponse.body,
    replay: replay.body,
    notices: [
      { authorId: firstSender, messageId: first.id },
      { authorId: secondSender, messageId: second.id },
    ],
  };
}

describe("canonical Discord ingress", () => {
  it("discord-ingress-013 replies to unconnected guild mentions with a setup link when the server has no installation", async () => {
    configureUnboundGateway();
    const guild = {
      guildId: uniqueDiscordSnowflake(),
      discordUserId: uniqueDiscordSnowflake(),
      botUserId: DISCORD_TEST_APPLICATION_ID,
    };
    const provider = mockDiscordProvider(guild);

    const delivered = await deliverUnconnectedMentions(guild, provider);

    expect(delivered.firstResponse).toMatchObject({
      ok: true,
      outcome: "ignored",
    });
    expect(delivered.replay).toMatchObject({ ok: true, outcome: "ignored" });
    expectSetupNotices(provider, guild.guildId, delivered.notices);
  });

  it("discord-ingress-009 ignores unmentioned guild chatter without any chat or provider side effect", async () => {
    const actor = await connectedMember();
    const provider = mockDiscordProvider(actor);
    const chatter = {
      ...discordMessageForTest(actor, {
        channelId: provider.guildChannelId,
        content: "just chatting with the team",
      }),
      mentions: [],
    };

    const response = await postDiscordMessage(context, chatter);
    await flushWaitUntilForTest();

    expect(response.body).toMatchObject({ ok: true, outcome: "ignored" });
    await expect(discordChatThreads(context, actor)).resolves.toHaveLength(0);
    expect(provider.sentMessages).toHaveLength(0);
    expect(provider.channels.size).toBe(2);
  });

  it("discord-ingress-012 replies to unconnected guild mentions with a setup link when the server has an installation", async () => {
    const installer = await connectedMember();
    const provider = mockDiscordProvider(installer);

    const delivered = await deliverUnconnectedMentions(installer, provider);

    expect(delivered.firstResponse).toMatchObject({
      ok: true,
      outcome: "ignored",
    });
    expect(delivered.replay).toMatchObject({ ok: true, outcome: "ignored" });
    expectSetupNotices(provider, installer.guildId, delivered.notices);
    await expect(discordChatThreads(context, installer)).resolves.toHaveLength(
      0,
    );
  });

  async function multiWorkspaceDmSender() {
    configureUnboundGateway();
    const authOrg = createAuthOrgBddApi(context);
    const userId = `user_discord_${randomUUID()}`;
    const discordUserId = uniqueDiscordSnowflake();
    const workspaces = [
      { userId, orgId: `org_discord_${randomUUID()}`, orgRole: "org:admin" },
      { userId, orgId: `org_discord_${randomUUID()}`, orgRole: "org:admin" },
    ] as const;
    for (const workspace of workspaces) {
      await authOrg.provisionWorkspace(authOrg.user(workspace));
    }
    mockDiscordMemberships(context, workspaces);
    const first = await createPublicDiscordBinding(context, {
      ...workspaces[0],
      flow: "install",
      discordUserId,
      botUserId: DISCORD_TEST_APPLICATION_ID,
    });
    await createPublicDiscordBinding(context, {
      ...workspaces[1],
      flow: "install",
      discordUserId,
      botUserId: DISCORD_TEST_APPLICATION_ID,
    });
    const provider = mockDiscordProvider(first);
    return { authOrg, workspaces, first, provider };
  }

  it("discord-ingress-053 (1/2) ignores both DMs and asks once to choose a workspace with /connect", async () => {
    const { first, provider } = await multiWorkspaceDmSender();

    const responses = [];
    for (const content of ["first question", "second question"]) {
      const dm = discordMessageForTest(first, {
        channelId: provider.dmChannelId,
        content,
        guild: false,
      });
      responses.push((await postDiscordMessage(context, dm)).body);
      await flushWaitUntilForTest();
    }

    for (const response of responses) {
      expect(response).toMatchObject({ ok: true, outcome: "ignored" });
    }
    expect(provider.sentMessages).toHaveLength(1);
    expect(provider.sentMessages[0]?.channel_id).toBe(provider.dmChannelId);
    expect(provider.sentMessages[0]?.content).toContain("/connect");
  });

  it("discord-ingress-053 (2/2) creates no chat in either eligible workspace after ambiguous DMs", async () => {
    const { authOrg, workspaces, first, provider } =
      await multiWorkspaceDmSender();
    const owners = [];
    for (const workspace of workspaces) {
      owners.push({
        ...workspace,
        sinceSetupSeqId: await threadEventCursor(
          context,
          authOrg.user(workspace),
        ),
      });
    }

    for (const content of ["first question", "second question"]) {
      const dm = discordMessageForTest(first, {
        channelId: provider.dmChannelId,
        content,
        guild: false,
      });
      await postDiscordMessage(context, dm);
      await flushWaitUntilForTest();
    }

    for (const owner of owners) {
      await expect(discordChatThreads(context, owner)).resolves.toHaveLength(0);
    }
  });

  it("discord-ingress-052 tells an unconnected DM sender how to connect about once an hour", async () => {
    configureUnboundGateway();
    const sender = {
      guildId: uniqueDiscordSnowflake(),
      discordUserId: uniqueDiscordSnowflake(),
      botUserId: DISCORD_TEST_APPLICATION_ID,
    };
    const provider = mockDiscordProvider(sender);
    const start = now();
    mockNow(start);
    function directMessage(content: string) {
      return discordMessageForTest(sender, {
        channelId: provider.dmChannelId,
        content,
        guild: false,
      });
    }

    const first = directMessage("hello");
    const firstResponse = await postDiscordMessage(context, first);
    await flushWaitUntilForTest();
    await postDiscordMessage(context, first);
    await postDiscordMessage(context, directMessage("are you there?"));
    await flushWaitUntilForTest();
    mockNow(start + 10 * 60_000);
    await postDiscordMessage(context, directMessage("ten minutes later"));
    await flushWaitUntilForTest();
    const noticesWithinTheHour = provider.sentMessages.length;
    mockNow(start + 61 * 60_000);
    await Promise.all([
      postDiscordMessage(context, directMessage("an hour later")),
      postDiscordMessage(context, directMessage("and again")),
    ]);
    await flushWaitUntilForTest();

    expect(firstResponse.body).toMatchObject({ ok: true, outcome: "ignored" });
    expect(noticesWithinTheHour).toBe(1);
    const notice = provider.sentMessages[0];
    expect(notice?.channel_id).toBe(provider.dmChannelId);
    const button = notice?.components?.[0]?.components[0];
    expect(button?.label).toBe("Connect");
    const link = new URL(button?.url ?? "");
    expect(link.pathname).toBe(INTEGRATION_SETTINGS_PATHS.discord);
    expect(link.searchParams.has("guild_id")).toBeFalsy();
    expect(provider.sentMessages).toHaveLength(2);
  });

  it("discord-ingress-022 requires the sender to create public threads even when the bot is an administrator", async () => {
    const actor = await connectedMember();
    const provider = mockDiscordProvider(actor);
    useGuildRoles(actor, {
      everyone: MESSAGE_ACCESS,
      sender: 0n,
      bot: DiscordPermission.Administrator,
    });
    const mention = guildMention(
      actor,
      provider.guildChannelId,
      actor.discordUserId,
    );

    const response = await postDiscordMessage(context, mention);
    await flushWaitUntilForTest();
    const replay = await postDiscordMessage(
      context,
      mention,
      `MESSAGE_CREATE:${mention.id}:replay`,
    );
    await flushWaitUntilForTest();

    expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
    expect(replay.body).toMatchObject({ ok: true, outcome: "duplicate" });
    expect(provider.channels.size).toBe(2);
    await expect(threadEventText(actor)).resolves.not.toContain("please help");
    expect(provider.sentMessages).toHaveLength(1);
    expect(provider.sentMessages[0]?.channel_id).toBe(provider.guildChannelId);
    expect(provider.sentMessages[0]?.content).toBe(PROCESSING_FAILURE);
  });

  it("discord-ingress-023 requires the bot to create public threads even when the sender is an administrator", async () => {
    const actor = await connectedMember();
    const provider = mockDiscordProvider(actor);
    useGuildRoles(actor, {
      everyone: MESSAGE_ACCESS,
      sender: DiscordPermission.Administrator,
      bot: 0n,
    });
    const mention = guildMention(
      actor,
      provider.guildChannelId,
      actor.discordUserId,
    );

    const response = await postDiscordMessage(context, mention);
    await flushWaitUntilForTest();
    const replay = await postDiscordMessage(
      context,
      mention,
      `MESSAGE_CREATE:${mention.id}:replay`,
    );
    await flushWaitUntilForTest();

    expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
    expect(replay.body).toMatchObject({ ok: true, outcome: "duplicate" });
    expect(provider.channels.size).toBe(2);
    await expect(threadEventText(actor)).resolves.not.toContain("please help");
    expect(provider.sentMessages).toHaveLength(1);
    expect(provider.sentMessages[0]?.channel_id).toBe(provider.guildChannelId);
    expect(provider.sentMessages[0]?.content).toBe(PROCESSING_FAILURE);
  });

  it("discord-ingress-031 admits nothing when a sender role overwrite denies public-thread creation", async () => {
    const actor = await connectedMember();
    const provider = mockDiscordProvider(actor);
    const { senderRoleId } = useGuildRoles(actor, {
      everyone: MESSAGE_ACCESS,
      sender: DiscordPermission.CreatePublicThreads,
      bot: DiscordPermission.Administrator,
    });
    const channel = provider.channels.get(provider.guildChannelId);
    if (!channel) {
      throw new Error("Expected the guild channel");
    }
    channel.permission_overwrites = [
      {
        id: senderRoleId,
        type: 0,
        allow: "0",
        deny: DiscordPermission.CreatePublicThreads.toString(),
      },
    ];

    const response = await postDiscordMessage(
      context,
      guildMention(actor, provider.guildChannelId, actor.discordUserId),
    );
    await flushWaitUntilForTest();

    expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
    expect(provider.channels.size).toBe(2);
    await expect(threadEventText(actor)).resolves.not.toContain("please help");
  });
});

describe("canonical Discord ingress runs", () => {
  const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });
  const runsApi = createRunsApi(context);

  function discordApi() {
    return setupApp({ context, routes: integrationsDiscordRoutes })(
      integrationsDiscordContract,
    );
  }

  function signInMember(
    actor: Pick<ConnectedDiscordActor, "userId" | "orgId">,
  ) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );
    return SESSION;
  }

  async function setupTwoOrgDiscordUser() {
    const first = await setupConnectedDiscordActor(context);
    const secondOrgId = `org_discord_${randomUUID()}`;
    const authOrg = createAuthOrgBddApi(context);
    const secondActor = authOrg.user({
      userId: first.userId,
      orgId: secondOrgId,
      orgRole: "org:admin",
    });
    await runsApi.grantProEntitlement(secondActor);
    await authOrg.provisionWorkspace(secondActor);
    await runsApi.ensurePersonalSubscriptionModel(secondActor, {
      model: "claude-fable-5-1",
    });
    const memberships = [
      {
        userId: first.userId,
        orgId: first.orgId,
        orgRole: "org:admin" as const,
      },
      {
        userId: first.userId,
        orgId: secondOrgId,
        orgRole: "org:admin" as const,
      },
    ];
    mockDiscordMemberships(context, memberships);
    const secondFixture = await createPublicDiscordBinding(context, {
      flow: "install",
      userId: first.userId,
      orgId: secondOrgId,
      orgRole: "org:admin",
      discordUserId: first.discordUserId,
      botUserId: DISCORD_TEST_APPLICATION_ID,
      guildName: "Second Discord guild",
    });
    mockDiscordMemberships(context, memberships);
    const second: ConnectedDiscordActor = {
      ...first,
      actor: secondActor,
      fixture: secondFixture,
      orgId: secondOrgId,
      guildId: secondFixture.guildId,
      connectionId: secondFixture.connectionId,
      sinceSetupSeqId: await threadEventCursor(context, secondActor),
    };
    return { first, second };
  }

  const launchedRuns: {
    readonly actor: ApiTestUser;
    readonly runId: string;
  }[] = [];

  afterEach(async () => {
    // End Runs the case left running while its provider fakes are still live.
    for (const run of launchedRuns.splice(0)) {
      await runsApi.requestCancelRun(run.actor, run.runId, [200, 404]);
    }
    await flushWaitUntilForTest();
  });

  async function launchedRun(
    owner: Pick<ConnectedDiscordActor, "actor" | "runnerGroup">,
    group = owner.runnerGroup,
  ) {
    const execution = await runsApi.nextReceivedExecution(group);
    launchedRuns.push({ actor: owner.actor, runId: execution.runId });
    return execution;
  }

  /** The member's single Discord chat and its submitted prompt inputs. */
  async function promptInputs(
    actor: Pick<ConnectedDiscordActor, "userId" | "orgId" | "sinceSetupSeqId">,
  ) {
    const threads = await discordChatThreads(context, actor);
    const events = await Promise.all(
      threads.map(async (thread) => {
        return await readProjectedChatEvents(context, {
          threadId: thread.id,
          headers: signInMember(actor),
        });
      }),
    );
    const flat = events.flat();
    const revoked = new Set(
      flat.flatMap((event) => {
        return "revokesEventId" in event && event.revokesEventId
          ? [event.revokesEventId]
          : [];
      }),
    );
    return {
      threads,
      // A pending input is revoked by the accepted input that carries its Run.
      inputs: flat.flatMap((event) => {
        return event.eventType === "input.prompt" && !revoked.has(event.id)
          ? [event]
          : [];
      }),
    };
  }

  /** The member's thread lifecycle since setup; one page is the full read. */
  async function threadLifecycle(
    actor: Pick<ConnectedDiscordActor, "userId" | "orgId" | "sinceSetupSeqId">,
  ) {
    const page = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).events({
        headers: signInMember(actor),
        query:
          actor.sinceSetupSeqId === undefined
            ? {}
            : { sinceSeqId: actor.sinceSetupSeqId },
      }),
      [200],
    );
    expect(page.body.hasMore).toBeFalsy();
    return page.body.events;
  }

  async function deliverParentMention(
    actor: ConnectedDiscordActor,
    provider: DiscordProvider,
    content: string,
  ) {
    const mention = discordMessageForTest(actor, {
      channelId: provider.guildChannelId,
      content: `<@${actor.botUserId}> ${content}`,
    });
    const response = await postDiscordMessage(context, mention);
    const execution = await launchedRun(actor);
    await flushWaitUntilForTest();
    return { response, execution };
  }

  it(
    "discord-ingress-006 admits one chat for a linked sender before workspace bootstrap, including replay",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      configureUnboundGateway();
      const authOrg = createAuthOrgBddApi(context);
      const workspace = {
        userId: `user_discord_${randomUUID()}`,
        orgId: `org_discord_${randomUUID()}`,
        orgRole: "org:admin",
      } as const;
      const user = authOrg.user(workspace);
      await runsApi.configureRunnerGroup();
      authOrg.acceptStorageWrites();
      runsApi.acceptStorageDownloads();
      await runsApi.grantProEntitlement(user);
      mockDiscordMemberships(context, [workspace]);
      const binding = await createPublicDiscordBinding(context, {
        ...workspace,
        flow: "install",
        botUserId: DISCORD_TEST_APPLICATION_ID,
      });
      const sinceSetupSeqId = await threadEventCursor(context, user);
      const actor = { ...binding, sinceSetupSeqId };
      const provider = mockDiscordProvider(actor);

      const mention = discordMessageForTest(actor, {
        channelId: provider.guildChannelId,
        content: `<@${actor.botUserId}> before bootstrap`,
      });
      const first = await postDiscordMessage(context, mention);
      await flushWaitUntilForTest();
      const sentAfterFirst = provider.sentMessages.length;
      const threadsAfterFirst = await discordChatThreads(context, actor);

      const replay = await postDiscordMessage(
        context,
        mention,
        `MESSAGE_CREATE:${mention.id}:replay`,
      );
      await flushWaitUntilForTest();

      expect(first.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(replay.body).toMatchObject({ ok: true, outcome: "duplicate" });
      expect(threadsAfterFirst).toHaveLength(1);
      await expect(discordChatThreads(context, actor)).resolves.toHaveLength(1);
      expect(provider.sentMessages).toHaveLength(sentAfterFirst);
    },
  );

  it(
    "discord-ingress-051 requires explicit DM org choice and keeps a replay bound to its original org",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { first, second } = await setupTwoOrgDiscordUser();
      const provider = mockDiscordProvider(first);

      const firstDm = discordMessageForTest(first, {
        channelId: provider.dmChannelId,
        content: "message for org one",
        guild: false,
      });
      const beforeSelect = await postDiscordMessage(context, firstDm);
      await flushWaitUntilForTest();
      expect(beforeSelect.body).toMatchObject({ ok: true, outcome: "ignored" });

      await accept(
        discordApi().setDmSelection({
          headers: signInMember(first),
          body: { connectionId: first.connectionId },
        }),
        [200],
      );
      const retried = await postDiscordMessage(
        context,
        firstDm,
        `MESSAGE_CREATE:${firstDm.id}:selected-org1`,
      );
      await runsApi.nextReceivedExecution(first.runnerGroup);
      expect(retried.body).toMatchObject({ ok: true, outcome: "accepted" });
      await expect(discordChatThreads(context, first)).resolves.toHaveLength(1);

      await accept(
        discordApi().setDmSelection({
          headers: signInMember(second),
          body: { connectionId: second.connectionId },
        }),
        [200],
      );
      const replayOnSecond = await postDiscordMessage(
        context,
        firstDm,
        `MESSAGE_CREATE:${firstDm.id}:replay-org2`,
      );
      await flushWaitUntilForTest();
      expect(replayOnSecond.body).toMatchObject({
        ok: true,
        outcome: "duplicate",
      });
      await expect(discordChatThreads(context, second)).resolves.toHaveLength(
        0,
      );

      const secondDm = discordMessageForTest(second, {
        channelId: provider.dmChannelId,
        content: "message for org two",
        guild: false,
      });
      const freshOnSecond = await postDiscordMessage(context, secondDm);
      await runsApi.nextReceivedExecution(first.runnerGroup);
      expect(freshOnSecond.body).toMatchObject({
        ok: true,
        outcome: "accepted",
      });
      await expect(discordChatThreads(context, second)).resolves.toHaveLength(
        1,
      );
    },
  );
  it(
    "discord-ingress-037 applies public-thread creation authority: sender admin despite overwrite",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      useGuildRoles(actor, {
        everyone: MESSAGE_ACCESS,
        sender: DiscordPermission.Administrator,
        bot:
          DiscordPermission.CreatePublicThreads |
          DiscordPermission.SendMessagesInThreads,
      });
      const parent = provider.channels.get(provider.guildChannelId);
      if (!parent) {
        throw new Error("Expected the guild parent channel");
      }
      parent.permission_overwrites = [
        {
          id: actor.discordUserId,
          type: 1,
          allow: "0",
          deny: DiscordPermission.CreatePublicThreads.toString(),
        },
      ];

      const { response, execution } = await deliverParentMention(
        actor,
        provider,
        "admin parent task",
      );
      const { threads, inputs } = await promptInputs(actor);

      expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(provider.channels.size).toBe(2);
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(inputs[0]?.runId).toBe(execution.runId);
      expect(execution.prompt).toContain("admin parent task");
    },
  );

  it(
    "discord-ingress-040 applies public-thread creation authority: announcement parent",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      useGuildRoles(actor, {
        everyone: MESSAGE_ACCESS,
        sender: DiscordPermission.CreatePublicThreads,
        bot:
          DiscordPermission.CreatePublicThreads |
          DiscordPermission.SendMessagesInThreads,
      });
      const parent = provider.channels.get(provider.guildChannelId);
      if (!parent) {
        throw new Error("Expected the guild parent channel");
      }
      parent.type = 5;

      const { response, execution } = await deliverParentMention(
        actor,
        provider,
        "announcement parent task",
      );
      const { threads, inputs } = await promptInputs(actor);

      expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(provider.channels.size).toBe(2);
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(inputs[0]?.runId).toBe(execution.runId);
      expect(execution.prompt).toContain("announcement parent task");
    },
  );
  it(
    "discord-ingress-011 uses the account's bot DM when its original server is no longer shared",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      provider.guildIds.delete(actor.guildId);
      const dm = discordMessageForTest(actor, {
        channelId: provider.dmChannelId,
        content: "dm after the server left",
        guild: false,
      });

      const response = await postDiscordMessage(context, dm);
      const execution = await launchedRun(actor);
      await flushWaitUntilForTest();
      const { threads, inputs } = await promptInputs(actor);

      expect(response.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(inputs[0]?.runId).toBe(execution.runId);
      expect(execution.prompt).toContain("dm after the server left");
    },
  );

  it(
    "discord-ingress-017 creates one owned input and run across concurrent relay retries",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const mention = discordMessageForTest(actor, {
        channelId: provider.guildChannelId,
        content: `<@${actor.botUserId}> relay retry task`,
      });

      const responses = await Promise.all([
        postDiscordMessage(context, mention, `MESSAGE_CREATE:${mention.id}:a`),
        postDiscordMessage(context, mention, `MESSAGE_CREATE:${mention.id}:b`),
      ]);
      const execution = await launchedRun(actor);
      await flushWaitUntilForTest();
      const { threads, inputs } = await promptInputs(actor);
      const projection = await threadEventText(actor);

      expect(
        responses
          .map((response) => {
            return response.body.outcome;
          })
          .sort(),
      ).toStrictEqual(["accepted", "duplicate"]);
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(inputs[0]).toMatchObject({
        runId: execution.runId,
        userMessage: {
          parts: expect.arrayContaining([
            { type: "text", text: "@Okou relay retry task" },
            {
              type: "source",
              kind: "discord",
              href: `https://discord.com/channels/${actor.guildId}/${provider.guildChannelId}/${mention.id}`,
            },
          ]),
        },
      });
      expect(execution.prompt).toContain("relay retry task");
      expect(projection).not.toContain(actor.connectionId);
      expect(projection).not.toContain("MESSAGE_CONTENT");
      expect(execution.prompt).toContain(
        "Discord MESSAGE_CONTENT is unavailable",
      );
    },
  );

  it(
    "discord-ingress-043 keeps two users in one physical Discord thread in separate owned chats",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const first = await setupConnectedDiscordActor(context);
      const second = await setupConnectedDiscordActor(context, {
        orgId: first.orgId,
        guildId: first.guildId,
        reuseOrganization: true,
      });
      await runsApi.ensurePersonalSubscriptionModel(second.actor, {
        model: "claude-fable-5-1",
      });
      mockDiscordMemberships(context, [
        { userId: first.userId, orgId: first.orgId, orgRole: "org:admin" },
        { userId: second.userId, orgId: second.orgId, orgRole: "org:admin" },
      ]);
      // The second setup configures the workspace Runner group both Runs use.
      const { runnerGroup } = second;
      const provider = mockDiscordProvider(first);
      const thread = provider.createThread(uniqueDiscordSnowflake());
      await postDiscordMessage(
        context,
        discordMessageForTest(first, {
          channelId: thread.id,
          content: `<@${first.botUserId}> first private task`,
        }),
      );
      await launchedRun(first, runnerGroup);

      await postDiscordMessage(
        context,
        discordMessageForTest(second, {
          channelId: thread.id,
          content: `<@${second.botUserId}> second private task`,
        }),
      );
      await launchedRun(second, runnerGroup);
      await flushWaitUntilForTest();
      const firstThreads = await discordChatThreads(context, first);
      const secondThreads = await discordChatThreads(context, second);
      const firstText = await threadEventText(first);
      const secondText = await threadEventText(second);

      expect(firstThreads).toHaveLength(1);
      expect(secondThreads).toHaveLength(1);
      expect(firstThreads[0]?.id).not.toBe(secondThreads[0]?.id);
      expect(firstText).toContain("first private task");
      expect(firstText).not.toContain("second private task");
      expect(secondText).toContain("second private task");
      expect(secondText).not.toContain("first private task");
    },
  );

  it(
    "discord-ingress-010 uses a connected account in another server after the bot leaves its original server",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const otherGuildId = uniqueDiscordSnowflake();
      const otherChannelId = uniqueDiscordSnowflake();
      provider.guildIds.add(otherGuildId);
      provider.channels.set(otherChannelId, {
        id: otherChannelId,
        type: 0,
        guild_id: otherGuildId,
        name: "other-general",
        permission_overwrites: [],
      });
      const otherSource = { ...actor, guildId: otherGuildId };

      const firstResponse = await postDiscordMessage(
        context,
        discordMessageForTest(otherSource, {
          channelId: otherChannelId,
          content: `<@${actor.botUserId}> task from the other server`,
        }),
      );
      const execution = await launchedRun(actor);
      await flushWaitUntilForTest();
      provider.guildIds.delete(otherGuildId);
      const secondResponse = await postDiscordMessage(
        context,
        discordMessageForTest(otherSource, {
          channelId: otherChannelId,
          content: `<@${actor.botUserId}> task after the bot left`,
        }),
      );
      await flushWaitUntilForTest();
      const { threads, inputs } = await promptInputs(actor);
      const status = await accept(
        discordApi().getStatus({ headers: signInMember(actor) }),
        [200],
      );

      expect(firstResponse.body).toMatchObject({
        ok: true,
        outcome: "accepted",
      });
      expect(secondResponse.body).toMatchObject({
        ok: true,
        outcome: "accepted",
      });
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(inputs[0]?.runId).toBe(execution.runId);
      expect(status.body).toMatchObject({
        isConnected: true,
        guildId: actor.guildId,
      });
    },
  );

  it(
    "discord-ingress-005 reads fresh permissions on the next message and does not type after revocation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const roles = useCallbackGuildRoles(actor, {
        everyone: MESSAGE_ACCESS | DiscordPermission.CreatePublicThreads,
        sender: 0n,
        bot: DiscordPermission.Administrator,
      });
      const first = await postDiscordMessage(
        context,
        discordMessageForTest(actor, {
          channelId: provider.guildChannelId,
          content: `<@${actor.botUserId}> authorized task`,
        }),
      );
      await launchedRun(actor);
      await flushWaitUntilForTest();
      const typingBeforeRevocation = [...provider.typingChannels];
      roles.current.everyone = 0n;

      const second = await postDiscordMessage(
        context,
        discordMessageForTest(actor, {
          channelId: provider.guildChannelId,
          content: `<@${actor.botUserId}> revoked task`,
        }),
      );
      await flushWaitUntilForTest();
      const { threads, inputs } = await promptInputs(actor);
      const projection = await threadEventText(actor);

      expect(first.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(second.body).toMatchObject({ ok: true });
      expect(provider.typingChannels).toStrictEqual(typingBeforeRevocation);
      expect(threads).toHaveLength(1);
      expect(inputs).toHaveLength(1);
      expect(projection).toContain("authorized task");
      expect(projection).not.toContain("revoked task");
    },
  );
  it(
    "discord-ingress-020 keeps deleted DM receipts consumed while a new message creates a new owned chat",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const chatFiles = createChatFilesBddApi(context);
      const original = discordMessageForTest(actor, {
        channelId: provider.dmChannelId,
        content: "original dm task",
        guild: false,
      });
      await postDiscordMessage(context, original);
      await launchedRun(actor);
      const [oldThread] = await discordChatThreads(context, actor);
      if (!oldThread) {
        throw new Error("Expected the original DM chat");
      }
      signInMember(actor);
      await chatFiles.deleteThread(actor.actor, oldThread.id);

      const replay = await postDiscordMessage(
        context,
        original,
        `MESSAGE_CREATE:${original.id}:replay`,
      );
      await flushWaitUntilForTest();
      const fresh = await postDiscordMessage(
        context,
        discordMessageForTest(actor, {
          channelId: provider.dmChannelId,
          content: "new dm task",
          guild: false,
        }),
      );
      await launchedRun(actor);
      await flushWaitUntilForTest();
      signInMember(actor);
      const oldMetadata = await chatFiles.requestReadThread(
        actor.actor,
        oldThread.id,
        [404],
      );
      const { threads, inputs } = await promptInputs(actor);
      const lifecycle = await threadLifecycle(actor);

      expect(replay.body).toMatchObject({ ok: true, outcome: "duplicate" });
      expect(fresh.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(oldMetadata.status).toBe(404);
      expect(threads).toHaveLength(1);
      expect(threads[0]?.id).not.toBe(oldThread.id);
      expect(inputs).toHaveLength(1);
      expect(
        lifecycle
          .filter((event) => {
            return event.kind === "created" || event.kind === "deleted";
          })
          .map((event) => {
            return [event.kind, event.chatThreadId];
          }),
      ).toStrictEqual([
        ["created", oldThread.id],
        ["deleted", oldThread.id],
        ["created", threads[0]?.id],
      ]);
    },
  );

  it(
    "discord-ingress-018 publishes one owned thread and created event for concurrent distinct messages on the same physical key",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const thread = provider.createThread(uniqueDiscordSnowflake());
      const messages = [
        "first concurrent input",
        "second concurrent input",
      ].map((content) => {
        return discordMessageForTest(actor, {
          channelId: thread.id,
          content: `<@${actor.botUserId}> ${content}`,
        });
      });

      const originals = await Promise.all(
        messages.map(async (message) => {
          return await postDiscordMessage(context, message);
        }),
      );
      const execution = await runsApi.nextReceivedExecution(actor.runnerGroup);
      await flushWaitUntilForTest();
      const before = await promptInputs(actor);
      const lifecycleBefore = await threadLifecycle(actor);
      const replays = await Promise.all(
        messages.map(async (message) => {
          return await postDiscordMessage(
            context,
            message,
            `MESSAGE_CREATE:${message.id}:replay`,
          );
        }),
      );
      await flushWaitUntilForTest();
      const after = await promptInputs(actor);
      const lifecycleAfter = await threadLifecycle(actor);
      // The second input stays queued behind this Run; end it with the case.
      await runsApi.requestCancelRun(actor.actor, execution.runId, [200]);
      await flushWaitUntilForTest();

      const created = lifecycleBefore.filter((event) => {
        return event.kind === "created";
      });
      const seqIds = lifecycleBefore.map((event) => {
        return event.seqId;
      });
      expect(
        originals.map((response) => {
          return response.body.outcome;
        }),
      ).toStrictEqual(["accepted", "accepted"]);
      expect(before.threads).toHaveLength(1);
      expect(
        before.inputs
          .flatMap((event) => {
            return event.userMessage.parts;
          })
          .filter((part) => {
            return part.type === "text";
          })
          .map((part) => {
            return part.text;
          })
          .sort(),
      ).toStrictEqual([
        "@Okou first concurrent input",
        "@Okou second concurrent input",
      ]);
      expect(created).toHaveLength(1);
      expect(created[0]).toMatchObject({
        chatThreadId: before.threads[0]?.id,
        selectedModel: "claude-fable-5-1",
        modelSettings: expect.any(Object),
        cloudBrowserEnabled: expect.any(Boolean),
      });
      expect(new Set(seqIds).size).toBe(seqIds.length);
      expect(seqIds).toStrictEqual(
        [...seqIds].sort((left, right) => {
          return left - right;
        }),
      );
      expect(
        replays.map((response) => {
          return response.body.outcome;
        }),
      ).toStrictEqual(["duplicate", "duplicate"]);
      expect(
        after.inputs.map((event) => {
          return event.id;
        }),
      ).toStrictEqual(
        before.inputs.map((event) => {
          return event.id;
        }),
      );
      expect(lifecycleAfter).toStrictEqual(lifecycleBefore);
    },
  );
  it(
    "discord-ingress-044 preserves account connections across temporary unavailability, bot removal, and replay",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const removal = {
        version: 1 as const,
        applicationId: DISCORD_TEST_APPLICATION_ID,
        eventType: "GUILD_DELETE" as const,
        eventId: `GUILD_DELETE:${actor.guildId}:removed`,
        payload: { id: actor.guildId },
      };
      const noticesBefore = channelsPublishedTo(
        context.mocks,
        "discord:changed",
      ).length;

      const unavailable = await postDiscordGatewayEnvelope(context, {
        ...removal,
        eventId: `GUILD_DELETE:${actor.guildId}:unavailable`,
        payload: { id: actor.guildId, unavailable: true },
      });
      const removed = await postDiscordGatewayEnvelope(context, removal);
      await flushWaitUntilForTest();
      const noticesAfterRemoval = channelsPublishedTo(
        context.mocks,
        "discord:changed",
      ).length;
      const reinstalled = await createPublicDiscordBinding(context, {
        flow: "install",
        userId: actor.userId,
        orgId: actor.orgId,
        orgRole: "org:admin",
        guildId: actor.guildId,
        botUserId: actor.botUserId,
        discordUserId: actor.discordUserId,
        guildName: "Discord test guild",
      });
      const replayed = await postDiscordGatewayEnvelope(context, removal);
      await flushWaitUntilForTest();
      const status = await accept(
        discordApi().getStatus({ headers: signInMember(actor) }),
        [200],
      );
      const mention = await postDiscordMessage(
        context,
        discordMessageForTest(actor, {
          channelId: provider.guildChannelId,
          content: `<@${actor.botUserId}> after reinstall`,
        }),
      );
      const execution = await launchedRun(actor);
      await flushWaitUntilForTest();
      const { inputs } = await promptInputs(actor);

      expect(unavailable.body).toMatchObject({ ok: true, outcome: "ignored" });
      expect(removed.body).toMatchObject({ ok: true, outcome: "ignored" });
      expect(replayed.body).toMatchObject({ ok: true, outcome: "ignored" });
      expect(noticesAfterRemoval).toBe(noticesBefore);
      expect(reinstalled.connectionId).toBe(actor.connectionId);
      expect(status.body).toMatchObject({
        isConnected: true,
        guildId: actor.guildId,
      });
      expect(mention.body).toMatchObject({ ok: true, outcome: "accepted" });
      expect(inputs).toHaveLength(1);
      expect(inputs[0]?.runId).toBe(execution.runId);
    },
  );
});

const CALLBACK_SESSION = Object.freeze({
  authorization: "Bearer clerk-session",
});

const THREAD_MEMBER_PERMISSIONS =
  DiscordPermission.ViewChannel |
  DiscordPermission.ReadMessageHistory |
  DiscordPermission.SendMessagesInThreads;

function useCallbackGuildRoles(
  actor: Pick<ConnectedDiscordActor, "guildId" | "botUserId">,
  initial: {
    readonly everyone: bigint;
    readonly sender: bigint;
    readonly bot: bigint;
  },
) {
  const senderRoleId = uniqueDiscordSnowflake();
  const botRoleId = uniqueDiscordSnowflake();
  const current = { ...initial };
  server.use(
    http.get(`${DISCORD_API}/guilds/${actor.guildId}/roles`, () => {
      return HttpResponse.json([
        {
          id: actor.guildId,
          name: "@everyone",
          permissions: current.everyone.toString(),
        },
        {
          id: senderRoleId,
          name: "Member",
          permissions: current.sender.toString(),
        },
        {
          id: botRoleId,
          name: "Okou bot",
          permissions: current.bot.toString(),
        },
      ]);
    }),
    http.get(
      `${DISCORD_API}/guilds/${actor.guildId}/members/:userId`,
      ({ params }) => {
        const userId = String(params.userId);
        const isBot = userId === actor.botUserId;
        return HttpResponse.json({
          user: { id: userId, username: isBot ? "Okou" : "member", bot: isBot },
          roles: isBot ? [botRoleId] : [senderRoleId],
        });
      },
    ),
  );
  return { current, senderRoleId, botRoleId };
}

function callbackSandboxHeaders(sandboxToken: string): {
  readonly authorization: string;
} {
  return { authorization: `Bearer ${sandboxToken}` };
}

describe("internal Discord run callbacks", () => {
  const runsApi = createRunsApi(context);
  const webhooks = createWebhookCallbackApi(context);

  async function readThreadEvents(
    actor: Pick<ConnectedDiscordActor, "userId" | "orgId">,
    threadId: string,
  ): Promise<readonly ChatEvent[]> {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );
    return await readProjectedChatEvents(context, {
      threadId,
      headers: CALLBACK_SESSION,
    });
  }

  async function submitAssistantCompletion(args: {
    readonly runId: string;
    readonly sandboxToken: string;
    readonly answer: string;
    readonly repeat?: boolean;
  }): Promise<void> {
    await submitRunOutputCompletion({
      runId: args.runId,
      sandboxToken: args.sandboxToken,
      events: [
        {
          type: "assistant",
          sequenceNumber: 1,
          message: { content: [{ type: "text", text: args.answer }] },
        },
        { type: "result", sequenceNumber: 2, result: args.answer },
      ],
      ...(args.repeat ? { repeat: true } : {}),
    });
  }

  /** Posts the events, then completes through the highest sequence. A repeat
   * resends the completion, as the Runner does after a lost response. */
  async function submitRunOutputCompletion(args: {
    readonly runId: string;
    readonly sandboxToken: string;
    readonly events: Parameters<
      typeof webhooks.requestAgentEvents
    >[0]["events"];
    readonly repeat?: boolean;
  }): Promise<void> {
    const headers = callbackSandboxHeaders(args.sandboxToken);
    await webhooks.requestAgentEvents(
      { runId: args.runId, events: args.events },
      headers,
      [200],
    );
    const body = {
      runId: args.runId,
      exitCode: 0,
      lastEventSequence: Math.max(
        ...args.events.map((event) => {
          return event.sequenceNumber;
        }),
      ),
      completion: {},
    };
    await webhooks.requestAgentComplete(body, headers, [200]);
    await flushWaitUntilForTest();
    if (args.repeat) {
      await webhooks.requestAgentComplete(body, headers, [200]);
      await flushWaitUntilForTest();
    }
  }

  async function threadRunOutputs(
    actor: Pick<ConnectedDiscordActor, "userId" | "orgId">,
    runId: string,
  ): Promise<readonly string[]> {
    const threads = await discordChatThreads(context, actor);
    expect(threads).toHaveLength(1);
    const threadId = threads[0]?.id;
    if (!threadId) {
      throw new Error("Expected the Discord chat thread");
    }
    const events = await readThreadEvents(actor, threadId);
    return events.flatMap((event) => {
      return event.eventType === "output.message" && event.runId === runId
        ? [event.content]
        : [];
    });
  }

  async function startThreadRun(args: {
    readonly content: string;
    readonly id?: string;
    readonly privateThread?: boolean;
  }) {
    const actor = await setupConnectedDiscordActor(context);
    const provider = mockDiscordProvider(actor);
    const thread = provider.createThread(uniqueDiscordSnowflake());
    if (args.privateThread) {
      thread.type = 12;
    }
    const message = discordMessageForTest(actor, {
      id: args.id,
      channelId: thread.id,
      content: `<@${actor.botUserId}> ${args.content}`,
    });
    await postDiscordMessage(context, message);
    const execution = await runsApi.nextReceivedExecution(actor.runnerGroup);
    return { actor, provider, thread, message, execution };
  }

  it(
    "internal-callbacks-discord-021 delivers the final reply after the thread auto-archives during the run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { provider, thread, execution } = await startThreadRun({
        content: "Auto-archive while running",
      });

      thread.thread_metadata = {
        archived: true,
        locked: false,
        auto_archive_duration: 1440,
        archive_timestamp: nowDate().toISOString(),
      };

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Delivered to auto-archived thread.",
      });

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: thread.id,
        content: "Delivered to auto-archived thread.",
      });
    },
  );

  it(
    "internal-callbacks-discord-049 sends the completion notice instead of the result when the Run streamed no assistant text",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Summarize without streaming",
      });

      await submitRunOutputCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        events: [
          { type: "result", sequenceNumber: 0, result: "Result-only summary." },
        ],
      });

      // A framework result is not a reply; only output messages are.
      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: thread.id,
        content: "Task completed successfully.",
      });
      await expect(
        threadRunOutputs(actor, execution.runId),
      ).resolves.toStrictEqual(["Task completed successfully."]);
    },
  );

  it(
    "internal-callbacks-discord-050 replies with the last streamed message even when a newer result differs",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Check the deploy and report",
      });

      await submitRunOutputCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: {
              content: [{ type: "text", text: "Reading the deploy logs." }],
            },
          },
          { type: "result", sequenceNumber: 1, result: "Deploy is healthy." },
        ],
      });

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: thread.id,
        content: "Reading the deploy logs.",
      });
      await expect(
        threadRunOutputs(actor, execution.runId),
      ).resolves.toStrictEqual(["Reading the deploy logs."]);
    },
  );

  it(
    "internal-callbacks-discord-051 keeps one reply when the Runner resends its output and completion",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Answer despite lost responses",
      });
      const events = [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: { content: [{ type: "text", text: "Survives resends." }] },
        },
        { type: "result", sequenceNumber: 1, result: "Survives resends." },
      ];

      // Lost responses make the Runner resend the batch and the completion.
      await webhooks.requestAgentEvents(
        { runId: execution.runId, events },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await submitRunOutputCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        events,
        repeat: true,
      });

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: thread.id,
        content: "Survives resends.",
      });
      await expect(
        threadRunOutputs(actor, execution.runId),
      ).resolves.toStrictEqual(["Survives resends."]);
    },
  );

  it(
    "internal-callbacks-discord-003 keeps typing in the source DM and keeps the reply in the existing DM",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = now();
      mockNow(start);
      onTestFinished(() => {
        clearMockNow();
      });
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);

      const dm = discordMessageForTest(actor, {
        channelId: provider.dmChannelId,
        content: "Check my DM request",
        guild: false,
      });
      await postDiscordMessage(context, dm);
      const execution = await runsApi.nextReceivedExecution(actor.runnerGroup);

      await flushWaitUntilForTest();
      const typingBeforeHeartbeat = [...provider.typingChannels];
      expect(new Set(typingBeforeHeartbeat)).toStrictEqual(
        new Set([provider.dmChannelId]),
      );
      const channelCountBeforeHeartbeat = provider.channels.size;

      mockNow(start + 9000);
      await webhooks.requestIntegrationHeartbeat(
        "discord",
        { runId: execution.runId },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      expect(provider.typingChannels).toStrictEqual([
        ...typingBeforeHeartbeat,
        provider.dmChannelId,
      ]);
      expect(provider.sentMessages).toHaveLength(0);

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "DM answer delivered.",
        repeat: true,
      });

      expect(provider.channels.size).toBe(channelCountBeforeHeartbeat);
      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: provider.dmChannelId,
        content: "DM answer delivered.",
      });
    },
  );

  it(
    "internal-callbacks-discord-005 reuses a thread created by the user while the answer is being prepared",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);
      const roles = useCallbackGuildRoles(actor, {
        everyone: 0n,
        sender:
          THREAD_MEMBER_PERMISSIONS |
          DiscordPermission.SendMessages |
          DiscordPermission.CreatePublicThreads,
        bot: DiscordPermission.Administrator,
      });

      const mention = discordMessageForTest(actor, {
        channelId: provider.guildChannelId,
        content: `<@${actor.botUserId}> prepare release notes`,
      });
      await postDiscordMessage(context, mention);
      const execution = await runsApi.nextReceivedExecution(actor.runnerGroup);

      const userThread = provider.createThread(mention.id);
      userThread.name = "User-created release thread";
      roles.current.sender = THREAD_MEMBER_PERMISSIONS;

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Release notes are ready.",
      });

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: userThread.id,
        content: "Release notes are ready.",
      });
      expect(provider.channels.get(userThread.id)?.name).toBe(
        "User-created release thread",
      );
    },
  );

  it(
    "internal-callbacks-discord-009 moves typing and the final reply to the thread opened by an in-run message",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = now();
      mockNow(start);
      onTestFinished(() => {
        clearMockNow();
      });
      const actor = await setupConnectedDiscordActor(context);
      const provider = mockDiscordProvider(actor);

      const mention = discordMessageForTest(actor, {
        channelId: provider.guildChannelId,
        content: `<@${actor.botUserId}> send progress then finish`,
      });
      await postDiscordMessage(context, mention);
      const execution = await runsApi.nextReceivedExecution(actor.runnerGroup);
      const okouToken = execution.platformEnvironment.OKOU_TOKEN;
      if (!okouToken) {
        throw new Error("Expected the Discord run to issue an OKOU_TOKEN");
      }

      const updateResponse = await accept(
        setupApp({ context, routes: integrationsDiscordMessageRoutes })(
          integrationsDiscordMessageContract,
        ).sendMessage({
          headers: { authorization: `Bearer ${okouToken}` },
          body: {
            channelId: mention.id,
            guildId: actor.guildId,
            text: "Working on your request now.",
          },
        }),
        [200],
      );
      expect(updateResponse.body.messages).toHaveLength(1);
      expect(updateResponse.body.messages[0]?.channelId).toBe(mention.id);

      await flushWaitUntilForTest();
      const typingBeforeHeartbeat = [...provider.typingChannels];
      expect(new Set(typingBeforeHeartbeat)).toStrictEqual(
        new Set([provider.guildChannelId]),
      );

      mockNow(start + 9000);
      await webhooks.requestIntegrationHeartbeat(
        "discord",
        { runId: execution.runId },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      expect(provider.typingChannels).toStrictEqual([
        ...typingBeforeHeartbeat,
        mention.id,
      ]);

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Final answer in opened thread.",
      });

      expect(provider.sentMessages).toHaveLength(2);
      expect(provider.sentMessages[0]?.channel_id).toBe(mention.id);
      expect(provider.sentMessages[0]?.content).toContain(
        "Working on your request now.",
      );
      expect(provider.sentMessages[1]).toMatchObject({
        channel_id: mention.id,
        content: "Final answer in opened thread.",
      });
    },
  );

  it(
    "internal-callbacks-discord-011 delivers canonical output after a long task to the native thread exactly once",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = now();
      mockNow(start);
      onTestFinished(() => {
        clearMockNow();
      });
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Run a sixteen-minute report",
      });

      mockNow(start + 16 * 60_000);
      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Long task report finished.",
      });

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]).toMatchObject({
        channel_id: thread.id,
        content: "Long task report finished.",
      });

      const threads = await discordChatThreads(context, actor);
      expect(threads).toHaveLength(1);
      const threadId = threads[0]?.id;
      if (!threadId) {
        throw new Error("Expected the Discord chat thread");
      }
      const events = await readThreadEvents(actor, threadId);
      const completions = events.filter((event) => {
        return (
          event.eventType === "run.completed" && event.runId === execution.runId
        );
      });
      expect(completions).toHaveLength(1);
    },
  );

  it(
    "internal-callbacks-discord-013 delivers a long reply in order to the original destination",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { provider, thread, execution } = await startThreadRun({
        content: "Produce a long multi-part summary",
      });
      const longAnswer = Array.from({ length: 60 }, (_unused, index) => {
        return `Line ${String(index + 1).padStart(2, "0")}: ${"abcdefghij".repeat(6)}`;
      }).join("\n");
      expect(longAnswer.length).toBeGreaterThan(2000);

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: longAnswer,
      });

      expect(provider.sentMessages.length).toBeGreaterThan(1);
      for (const sent of provider.sentMessages) {
        expect(sent.channel_id).toBe(thread.id);
      }
      const reassembled = provider.sentMessages
        .map((sent) => {
          return sent.content;
        })
        .join("");
      expect(reassembled).toBe(longAnswer);
    },
  );

  it(
    "internal-callbacks-discord-014 delivers the canonical safe run error without exposing the internal failure",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Trigger an internal execution error",
      });
      const secretDiagnostic =
        "Internal stack trace https://private.invalid/secret-trace-014";

      await webhooks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          error: secretDiagnostic,
        },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      const threads = await discordChatThreads(context, actor);
      expect(threads).toHaveLength(1);
      const threadId = threads[0]?.id;
      if (!threadId) {
        throw new Error("Expected the Discord chat thread");
      }
      const events = await readThreadEvents(actor, threadId);
      const failedEvents = events.filter((event) => {
        return (
          event.eventType === "run.failed" && event.runId === execution.runId
        );
      });
      expect(failedEvents).toHaveLength(1);
      const safeError = failedEvents[0]?.content;
      expect(safeError).toBeTruthy();
      expect(safeError).not.toContain("secret-trace-014");

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]?.channel_id).toBe(thread.id);
      expect(provider.sentMessages[0]?.content).toContain(safeError ?? "");
      expect(provider.sentMessages[0]?.content).not.toContain(
        "secret-trace-014",
      );
    },
  );

  it(
    "internal-callbacks-discord-015 offers billing recovery when a running Discord task runs out of credits",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { provider, thread, execution } = await startThreadRun({
        content: "Run until credits are exhausted",
      });

      await webhooks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          failureReason: "insufficient_credits",
          error: "insufficient_credits",
        },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]?.channel_id).toBe(thread.id);
      expect(provider.sentMessages[0]?.content).toContain(
        "Insufficient credits",
      );
      expect(provider.sentMessages[0]?.content).toContain("?settings=billing");
    },
  );

  it(
    "internal-callbacks-discord-019 suppresses a final reply after channel revocation without losing canonical completion",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, provider, thread, execution } = await startThreadRun({
        content: "Deny channel before completion",
      });

      provider.deniedChannels.add(thread.id);
      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Channel revoked before delivery.",
      });

      const threads = await discordChatThreads(context, actor);
      expect(threads).toHaveLength(1);
      const threadId = threads[0]?.id;
      if (!threadId) {
        throw new Error("Expected the Discord chat thread");
      }
      const events = await readThreadEvents(actor, threadId);
      const completions = events.filter((event) => {
        return (
          event.eventType === "run.completed" && event.runId === execution.runId
        );
      });
      expect(completions).toHaveLength(1);
      expect(provider.sentMessages).toHaveLength(0);
    },
  );

  it(
    "internal-callbacks-discord-042 shows typing on admission and refreshes it from integration heartbeats until the reply",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = now();
      mockNow(start);
      onTestFinished(() => {
        clearMockNow();
      });
      const { provider, thread, execution } = await startThreadRun({
        content: "Track typing through heartbeat and completion",
      });

      await flushWaitUntilForTest();
      const typingBeforeHeartbeat = [...provider.typingChannels];
      expect(new Set(typingBeforeHeartbeat)).toStrictEqual(
        new Set([thread.id]),
      );

      mockNow(start + 9000);
      const heartbeat = await webhooks.requestIntegrationHeartbeat(
        "discord",
        { runId: execution.runId },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      expect(heartbeat.body).toStrictEqual({
        ok: true,
        active: true,
      });
      expect(provider.typingChannels).toStrictEqual([
        ...typingBeforeHeartbeat,
        thread.id,
      ]);

      await submitAssistantCompletion({
        runId: execution.runId,
        sandboxToken: execution.sandboxToken,
        answer: "Done typing.",
      });
      expect(provider.sentMessages).toHaveLength(1);

      mockNow(start + 18_000);
      const lateHeartbeat = await webhooks.requestIntegrationHeartbeat(
        "discord",
        { runId: execution.runId },
        callbackSandboxHeaders(execution.sandboxToken),
        [200],
      );
      await flushWaitUntilForTest();

      expect(lateHeartbeat.body).toStrictEqual({ ok: true, active: false });
      expect(provider.typingChannels).toStrictEqual([
        ...typingBeforeHeartbeat,
        thread.id,
      ]);
    },
  );
});
