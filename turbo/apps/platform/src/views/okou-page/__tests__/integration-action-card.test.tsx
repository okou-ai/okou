import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { integrationsAgentPhoneContract as phoneApi } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsSlackContract } from "@okouai/api-contracts/contracts/integrations-slack";
import { integrationsWechatContract } from "@okouai/api-contracts/contracts/integrations-wechat";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import {
  findAction,
  queryAction,
  mockFeishu,
  mockTeams,
  mockSlack,
} from "./connector-integrations-test-helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  promptEvent,
  publishRunUpdate,
  completedEvent,
  createChatRunFixtures,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const prompt = "Continue setting up daily text alerts.";
const phone = "+15555550123";
const linkAttemptId = "bb77e50b-319a-454f-a83e-a8714c3cfe95";

function card(channel: string, threadId = RUN_THREAD_ID) {
  const query = new URLSearchParams({ callbackPrompt: prompt, threadId });
  return `https://app.okou.ai/settings/${channel}?${query}`;
}

function channelEvents(text: string) {
  const runId = crypto.randomUUID();
  return [
    assistantEvent({ id: "channel-setup", runId, seqId: 1, text }),
    completedEvent({ id: "channel-done", runId, seqId: 2 }),
  ];
}

function skipAlerts(runId: string) {
  return promptEvent({
    id: "later",
    runId,
    seqId: 3,
    text: "Skip the text alerts.",
  });
}

async function openChat(
  content: string | ReturnType<typeof channelEvents>,
  switches: Partial<Record<FeatureSwitchKey, boolean>> = {},
) {
  const input: {
    prompt?: string;
    clientEventId?: string;
    threadId?: string;
  }[] = [];
  createChatRunFixtures(context).installRunChat({
    chatEvents: typeof content === "string" ? channelEvents(content) : content,
    onSendRequest: (body) => {
      input.push(body);
    },
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: switches,
  });
  return input;
}

function phoneSetup(expired = false) {
  let issuedCode: string | null = null;
  context.mocks.data.agentPhoneIntegration({
    linked: false,
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.api(phoneApi.createLinkCode, ({ respond }) => {
    const issueExpired = expired && issuedCode === null;
    issuedCode = issueExpired ? "87654321" : "12345678";
    return respond(200, {
      code: issuedCode,
      linkAttemptId,
      expiresAt: new Date(
        now() + (issueExpired ? -1000 : 600_000),
      ).toISOString(),
    });
  });
  return () => {
    return issuedCode;
  };
}

test("shows a private phone QR inline and resumes exactly once after a verified binding", async () => {
  phoneSetup();
  const input = await openChat(card("agentphone"));
  const frame = await screen.findByTestId("integration-phone-card");
  await expect(
    within(frame).findByTestId("agentphone-link-qr"),
  ).resolves.toHaveAttribute("data-sms-href", `sms:${phone}?body=12345678`);
  expect(
    within(frame).getByText("Text Okou from your iPhone"),
  ).toBeInTheDocument();
  expect(input).toStrictEqual([]);
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    linkAttemptId,
    phoneHandle: "+15555550124",
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.ably.trigger("agentphone:changed");
  await within(frame).findByText("Phone number connected");
  expect(within(frame).getByRole("status")).toHaveTextContent(
    "You can now receive and reply to text alerts from Okou.",
  );
  expect(within(frame).queryByText(prompt)).not.toBeInTheDocument();
  expect(within(frame).queryByText("12345678")).not.toBeInTheDocument();
  expect(
    within(frame).queryByTestId("agentphone-open-messages"),
  ).not.toBeInTheDocument();
  context.mocks.ably.trigger("agentphone:changed");
  expect(screen.queryByTestId("agentphone-link-qr")).not.toBeInTheDocument();
  expect(input).toMatchObject([
    { threadId: RUN_THREAD_ID, prompt, clientEventId: expect.any(String) },
  ]);
});

test("opens Slack settings, waits for the member connection, and keeps the result in the same frame", async () => {
  context.mocks.http.get("https://app.okou.ai/settings/slack", () => {
    return new Response("Slack settings");
  });
  let linked = false;
  context.mocks.api(integrationsSlackContract.getStatus, ({ respond }) => {
    return respond(200, {
      isConnected: linked,
      isInstalled: true,
      isAdmin: true,
    });
  });
  const input = await openChat(card("slack"));
  const frame = await screen.findByTestId("integration-action-card");
  const action = await findAction("link", "Connect", frame);
  expect(action).toHaveAttribute("href", card("slack"));
  expect(action).toHaveAttribute("target", "_blank");
  click(action);
  expect(input).toStrictEqual([]);
  linked = true;
  context.mocks.ably.trigger("slack:changed");
  await within(frame).findByText("Connected");
  expect(within(frame).getByRole("status")).toHaveTextContent(
    "Mention Okou in a channel or send a direct message.",
  );
  expect(within(frame).queryByText(prompt)).not.toBeInTheDocument();
  expect(input).toMatchObject([{ threadId: RUN_THREAD_ID, prompt }]);
});

test("never creates a binding code for another conversation", async () => {
  const issuedCode = phoneSetup();
  const input = await openChat(card("agentphone", crypto.randomUUID()));
  await screen.findByTestId("unavailable-action-card");
  expect(issuedCode()).toBeNull();
  expect(input).toStrictEqual([]);
});

test.each([
  ["wechat", FeatureSwitchKey.WechatIntegration],
  ["feishu", FeatureSwitchKey.FeishuIntegration],
  ["lark", FeatureSwitchKey.LarkIntegration],
] as const)(
  "keeps disabled %s settings out of the card",
  async (channel, key) => {
    const input = await openChat(card(channel), { [key]: false });
    const frame = await screen.findByTestId("integration-action-card");
    await within(frame).findByText("Action unavailable");
    expect(queryAction("link", "Connect", frame)).not.toBeInTheDocument();
    expect(input).toStrictEqual([]);
  },
);

test("enabled WeChat opens its own setup without navigating through Works", async () => {
  context.mocks.api(integrationsWechatContract.status, ({ respond }) => {
    return respond(200, {
      configured: true,
      status: "disconnected",
      binding: null,
    });
  });
  await openChat(card("wechat"), {
    [FeatureSwitchKey.WechatIntegration]: true,
  });
  const frame = await screen.findByTestId("integration-action-card");
  await expect(findAction("link", "Connect", frame)).resolves.toHaveAttribute(
    "href",
    card("wechat"),
  );
});

test("replaying a previous turn cannot issue a new phone code", async () => {
  const issuedCode = phoneSetup();
  const input = await openChat([
    ...channelEvents(card("agentphone")),
    skipAlerts(crypto.randomUUID()),
  ]);
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByText("Action unavailable");
  expect(issuedCode()).toBeNull();
  expect(input).toStrictEqual([]);
});

test("a newer prompt supersedes the phone follow-up while its receipt is pending", async () => {
  phoneSetup();
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      requested.resolve();
      await release.promise;
      return respond(200, {
        threadId: params.threadId,
        eventId: params.eventId,
        status: "unavailable",
        input: null,
        replacement: null,
        runId: null,
        terminal: null,
      });
    },
  );
  const events = channelEvents(card("agentphone"));
  const input = await openChat(events);
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByTestId("agentphone-link-qr");
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    linkAttemptId,
    phoneHandle: "+15555550124",
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.ably.trigger("agentphone:changed");
  await requested.promise;
  const runId = crypto.randomUUID();
  events.push(skipAlerts(runId));
  publishRunUpdate();
  await within(frame).findByText("Action unavailable");
  release.resolve();
  events.push(
    assistantEvent({ id: "ack", runId, seqId: 4, text: "Alerts skipped." }),
  );
  publishRunUpdate();
  await screen.findByText("Alerts skipped.");
  expect(input).toStrictEqual([]);
  expect(within(frame).getByText("Action unavailable")).toBeInTheDocument();
});

test("only renews an expired QR on request", async () => {
  const issuedCode = phoneSetup(true);
  const input = await openChat(card("agentphone"));
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByText("Connection expired");
  expect(issuedCode()).toBe("87654321");
  expect(
    within(frame).queryByTestId("agentphone-link-qr"),
  ).not.toBeInTheDocument();
  click(await findAction("button", "Get a new code", frame));
  await expect(
    within(frame).findByTestId("agentphone-link-qr"),
  ).resolves.toHaveAttribute("data-sms-href", `sms:${phone}?body=12345678`);
  expect(input).toStrictEqual([]);
});

test("a previously connected account needs an explicit Continue", async () => {
  mockSlack(context, { isInstalled: true, isConnected: true });
  const input = await openChat(card("slack"));
  const frame = await screen.findByTestId("integration-action-card");
  const resume = await findAction("button", "Continue", frame);
  expect(input).toStrictEqual([]);
  click(resume);
  await within(frame).findByText("Connected");
  expect(input).toMatchObject([{ threadId: RUN_THREAD_ID, prompt }]);
});

function setupChannel(channel: string) {
  mockTeams(context);
  mockFeishu(context, {}, "feishu");
  mockFeishu(context, {}, "lark");
  context.mocks.data.githubIntegration(
    context.mocks.data.defaultGithubIntegration({
      isConnected: false,
      connectedGithubUsername: null,
      connectedGithubUserId: null,
    }),
  );
  context.mocks.api(
    integrationsWhatsappContract.getLinkStatus,
    ({ respond }) => {
      return respond(200, {
        linked: false,
        agentPhoneNumber: phone,
        configured: true,
      });
    },
  );
  if (channel === "telegram") {
    const id = "official";
    const username = "office_bot";
    context.mocks.data.telegramIntegration({
      statuses: [
        {
          id,
          username,
          avatarUrl: null,

          isOwner: true,
          isConnected: false,
          connectedUser: null,
          tokenStatus: "valid",
          official: {
            configured: true,

            linkedTelegramUserId: null,
          },
          domainConfigured: true,
          environment: {
            requiredSecrets: [],
            requiredVars: [],
            missingSecrets: [],
            missingVars: [],
          },
        },
      ],
      linkStatus: {
        linked: false,
        installation: {
          id,
          botUsername: username,
          loginBotId: "987654321",
          domainConfigured: true,
        },
      },
    });
  }
}

test.each([
  "teams",
  "feishu",
  "lark",
  "whatsapp",
  "telegram",
  "github",
  "email",
  "discord",
])("%s opens the channel setup page directly", async (channel) => {
  setupChannel(channel);
  const input = await openChat(card(channel), {
    [FeatureSwitchKey.FeishuIntegration]: true,
    [FeatureSwitchKey.LarkIntegration]: true,
  });
  const frame = await screen.findByTestId("integration-action-card");
  await expect(findAction("link", "Connect", frame)).resolves.toHaveAttribute(
    "href",
    card(channel),
  );
  expect(input).toStrictEqual([]);
});

test("the GitHub settings link opens installation without a signed mention", async () => {
  context.mocks.data.githubIntegration(null);
  await setupPage({ context, path: "/settings/github" });
  await expect(findAction("link", "Connect")).resolves.toHaveAttribute(
    "href",
    expect.stringContaining(
      "https://github.com/apps/okou-test/installations/new",
    ),
  );
});

test("a code redeemed in another chat cannot auto-send this card's prompt", async () => {
  phoneSetup();
  const input = await openChat(card("agentphone"));
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByTestId("agentphone-link-qr");
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    linkAttemptId: crypto.randomUUID(),
    phoneHandle: "+15555550124",
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.ably.trigger("agentphone:changed");
  await findAction("button", "Continue", frame);
  expect(input).toStrictEqual([]);
});
