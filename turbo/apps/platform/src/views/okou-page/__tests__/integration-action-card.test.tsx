import { integrationsAgentPhoneContract as phoneApi } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsSlackContract } from "@okouai/api-contracts/contracts/integrations-slack";
import { integrationsWechatContract } from "@okouai/api-contracts/contracts/integrations-wechat";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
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

async function openChat(
  text: string,
  switches: Partial<Record<FeatureSwitchKey, boolean>> = {},
  historical = false,
) {
  const input: {
    prompt?: string;
    clientEventId?: string;
    threadId?: string;
  }[] = [];
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      assistantEvent({ id: "channel-setup", runId, seqId: 1, text }),
      completedEvent({ id: "channel-done", runId, seqId: 2 }),
      ...(historical
        ? [
            promptEvent({
              id: "later",
              runId: crypto.randomUUID(),
              seqId: 3,
              text: "Skip the text alerts.",
            }),
          ]
        : []),
    ],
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
  const codes: string[] = [];
  context.mocks.data.agentPhoneIntegration({
    linked: false,
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.api(phoneApi.createLinkCode, ({ respond }) => {
    codes.push("12345678");
    return respond(200, {
      code: "12345678",
      linkAttemptId,
      expiresAt: new Date(
        now() + (expired && codes.length === 1 ? -1000 : 600_000),
      ).toISOString(),
    });
  });
  return codes;
}

test("shows a private phone QR inline and resumes exactly once after a verified binding", async () => {
  const codes = phoneSetup();
  const input = await openChat(card("agentphone"));
  const frame = await screen.findByTestId("integration-phone-card");
  await expect(
    within(frame).findByTestId("agentphone-link-qr"),
  ).resolves.toHaveAttribute("data-sms-href", `sms:${phone}?body=12345678`);
  expect(within(frame).getByText("Text Okou from your iPhone")).toBeVisible();
  expect(codes).toHaveLength(1);
  expect(input).toStrictEqual([]);
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    linkAttemptId,
    phoneHandle: "+15555550124",
    configured: true,
    agentPhoneNumber: phone,
  });
  context.mocks.ably.trigger("agentphone:changed");
  await waitFor(() => {
    return expect(input).toHaveLength(1);
  });
  expect(input[0]).toMatchObject({
    threadId: RUN_THREAD_ID,
    prompt,
    clientEventId: expect.any(String),
  });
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
  expect(input).toHaveLength(1);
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
  const codes = phoneSetup();
  const input = await openChat(card("agentphone", crypto.randomUUID()));
  await screen.findByTestId("unavailable-action-card");
  expect(codes).toHaveLength(0);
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
  const codes = phoneSetup();
  const input = await openChat(card("agentphone"), {}, true);
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByText("Action unavailable");
  expect(codes).toHaveLength(0);
  expect(input).toStrictEqual([]);
});

test("only renews an expired QR on request", async () => {
  const codes = phoneSetup(true);
  const input = await openChat(card("agentphone"));
  const frame = await screen.findByTestId("integration-phone-card");
  await within(frame).findByText("Connection expired");
  expect(codes).toHaveLength(1);
  click(await findAction("button", "Get a new code", frame));
  await within(frame).findByTestId("agentphone-link-qr");
  expect(codes).toHaveLength(2);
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
