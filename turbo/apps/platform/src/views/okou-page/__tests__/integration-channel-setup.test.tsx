import { feishuBrowserConnectContract } from "@okouai/api-contracts/contracts/feishu-browser-connect";
import { integrationsAgentPhoneContract } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsDiscordContract } from "@okouai/api-contracts/contracts/integrations-discord";
import {
  integrationsSlackContract,
  type SlackOrgStatus,
} from "@okouai/api-contracts/contracts/integrations-slack";
import { integrationsTelegramContract } from "@okouai/api-contracts/contracts/integrations-telegram";
import { integrationsWechatContract } from "@okouai/api-contracts/contracts/integrations-wechat";
import { onboardingStatusContract } from "@okouai/api-contracts/contracts/onboarding";
import { slackConnectContract } from "@okouai/api-contracts/contracts/slack-connect";
import { slackOauthCallbackContract } from "@okouai/api-contracts/contracts/slack-oauth-callback";
import { teamsConnectContract } from "@okouai/api-contracts/contracts/teams-connect";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  platformFeishuCreateEnterpriseCustomAppImg,
  platformFeishuEventSubscriptionModeImg,
  platformFeishuPermissionsScopesBatchImportMenuImg,
  platformFeishuPermissionsScopesBatchImportReviewImg,
  platformLarkCreateAppForAgentImg,
} from "../../../lib/static-assets.ts";
import { now } from "../../../lib/time.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { queryBootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import { externalProtocolHandler } from "../../../test/mocks/external-protocol-handler.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import {
  findAction,
  getAction,
  getIntegrationCard,
  mockSlack,
  mockTeams,
  queryAction,
  setupIntegrationsPage,
} from "./connector-integrations-test-helpers.ts";
import {
  authorizationService,
  authorizeUrl,
  browserPeer,
  consentFragment,
  consentOpener,
  consentState,
  harbor,
  statusService,
  watchApproval,
} from "./discord-consent-fixtures.ts";
import {
  botWorkspace,
  installation,
  visitProvider,
} from "./provider-bot-fixtures.ts";

const context = testContext();

test("integrations-hub-status-006 the phone dialog copies its international destination", async () => {
  context.mocks.data.agentPhoneIntegration({
    linked: false,
    configured: true,
    agentPhoneNumber: "+13144386568",
  });
  context.mocks.api(
    integrationsAgentPhoneContract.createLinkCode,
    ({ respond }) => {
      return respond(200, {
        code: "53269531",
        expiresAt: new Date(now() + 600_000).toISOString(),
      });
    },
  );
  const clipboard = context.mocks.browser.clipboardWriteText();
  await setupIntegrationsPage(context);
  await screen.findByText("Phone");
  const card = getIntegrationCard("Phone");
  expect(card).toHaveTextContent(
    "Text Okou a rough idea from your iPhone and ask for a first draft.",
  );
  click(await findFastControl("button", /Connect/i, card));
  const dialog = await screen.findByRole("dialog", {
    name: "Text Okou from your iPhone",
  });
  await within(dialog).findByText("+1 (314) 438-6568");
  click(await findFastControl("button", /^Copy .*314/, dialog));
  await screen.findByText("Phone number copied");
  expect(clipboard.writes).toStrictEqual(["+13144386568"]);
});

test("integrations-hub-status-011 uninstalling the installed Teams integration asks for confirmation", async () => {
  mockTeams(context, { isInstalled: true, isConnected: true, isAdmin: true });
  await setupIntegrationsPage(context);
  await screen.findByText("Microsoft Teams");
  click(
    await findFastControl(
      "button",
      /option/i,
      getIntegrationCard("Microsoft Teams"),
    ),
  );
  click(await findFastControl("button", "Uninstall Microsoft Teams"));
  await expect(
    screen.findByRole("dialog", {
      name: "Uninstall Microsoft Teams integration?",
    }),
  ).resolves.toBeInTheDocument();
});

test("integrations-hub-status-002 Slack disconnect is reached from the installed workspace menu", async () => {
  let connected = true;
  context.mocks.api(integrationsSlackContract.getStatus, ({ respond }) => {
    return respond(200, {
      isConnected: connected,
      isInstalled: true,
      isAdmin: true,
      workspaceName: "Okou HQ",
      connectUrl: "https://slack.example.test/connect",
      scopeMismatch: false,
      installUrl: null,
      reinstallUrl: null,
    });
  });
  context.mocks.api(integrationsSlackContract.disconnect, ({ respond }) => {
    connected = false;
    return respond(200, { ok: true });
  });
  await setupIntegrationsPage(context);
  await screen.findByText(/Connected \(Okou HQ\)/);
  const card = getIntegrationCard("Slack");
  click(await findFastControl("button", /option/i, card));
  await findFastControl("button", "Uninstall");
  click(await findFastControl("button", "Disconnect"));
  await findFastControl("button", /Connect/i, card);
  expect(location.pathname).toBe("/works");
});

test("integrations-hub-status-012 installing Slack opens its installation destination and refreshes the original card", async () => {
  const installUrl = "https://slack.example.test/workspace/install";
  const connectUrl = "https://slack.example.test/member/connect";
  mockSlack(context, { isAdmin: true, installUrl, connectUrl });
  const opened = context.mocks.browser.open(null);
  await setupIntegrationsPage(context);
  await screen.findByText("Slack");
  click(
    await findFastControl("button", "Connect", getIntegrationCard("Slack")),
  );
  const tab = opened.calls.find((entry) => {
    return entry.target === "_blank";
  });
  expect(tab).toBeDefined();
  const url = new URL(tab!.url!);
  expect(url.origin + url.pathname).toBe(installUrl);
  mockSlack(context, {
    isInstalled: true,
    isConnected: true,
    workspaceName: "Verified workspace",
    isAdmin: true,
    installUrl,
    connectUrl,
  });
  context.mocks.ably.trigger("slack:changed");
  await within(getIntegrationCard("Slack")).findByText(
    "Connected (Verified workspace)",
  );
  expect(location.pathname).toBe("/works");
});

test("integrations-hub-status-001 linked channels and GitHub authorization stay on the Works page", async () => {
  const github = context.mocks.data.defaultGithubIntegration({
    isConnected: false,
    connectedGithubUsername: null,
    connectedGithubUserId: null,
  });
  context.mocks.data.githubIntegration(github);
  mockSlack(context, {
    isAdmin: true,
    isInstalled: true,
    isConnected: true,
    scopeMismatch: true,
    workspaceName: "Okou HQ",
    reinstallUrl: "https://slack.example.test/update",
  });
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    phoneHandle: "+15555551212",
    configured: true,
    agentPhoneNumber: "+19039853128",
  });
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  const opened = context.mocks.browser.open(popup);
  await setupIntegrationsPage(context);
  await screen.findByText("Connected (Okou HQ)");
  expect(
    getAction("button", "Update Permissions", getIntegrationCard("Slack")),
  ).toBeInTheDocument();
  expect(getIntegrationCard("Phone")).toHaveTextContent("+15555551212");
  await findFastControl("button", "Connect", getIntegrationCard("Discord"));
  expect(screen.queryByText("Feishu")).not.toBeInTheDocument();
  click(
    await findFastControl("button", "Connect", getIntegrationCard("GitHub")),
  );
  const tab = opened.calls.find((call) => {
    return call.target === "_blank";
  });
  expect(tab).toBeDefined();
  const authorization = new URL(popup.location.href);
  expect(authorization.origin + authorization.pathname).toBe(
    "https://github.com/login/oauth/authorize",
  );
  context.mocks.data.githubIntegration(
    context.mocks.data.defaultGithubIntegration(),
  );
  context.mocks.ably.trigger("github:changed");
  await within(getIntegrationCard("GitHub")).findByText("Connected (@octocat)");
});

test("integrations-hub-status-005 Telegram accepts Alice through the official bot authorization tab", async () => {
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
  context.mocks.api(
    integrationsTelegramContract.getLinkStatus,
    ({ respond }) => {
      return respond(200, {
        linked: false,
        installation: {
          id,
          botUsername: username,
          loginBotId: "987654321",
          domainConfigured: true,
        },
      });
    },
  );
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  const delivery = vi.spyOn(popup, "postMessage");
  const opened = context.mocks.browser.open(popup);
  await setupIntegrationsPage(context);
  await screen.findByText("Telegram");
  click(
    await findFastControl("button", "Connect", getIntegrationCard("Telegram")),
  );
  await waitFor(() => {
    return expect(popup.location.href).toContain(
      "https://oauth.telegram.org/auth?",
    );
  });
  expect(new URL(popup.location.href).searchParams.get("bot_id")).toBe(
    "987654321",
  );
  expect(opened.calls[0]?.target).toBe("_blank");
  const callback = new URL(
    new URL(popup.location.href).searchParams.get("return_to")!,
  );
  const envelope = {
    protocol: 2,
    operationId: callback.searchParams.get("operationId"),
    bot: callback.searchParams.get("bot"),
  };
  const source = { origin: callback.origin, source: popup };
  context.mocks.browser.message(
    { ...envelope, type: "telegram-auth-bridge-ready" },
    source,
  );
  context.mocks.browser.message(
    {
      ...envelope,
      type: "telegram-auth",
      data: {
        id: 1234,
        first_name: "Alice",
        username: "alice",
        auth_date: 123_456,
        hash: "c".repeat(64),
      },
    },
    source,
  );
  await waitFor(() => {
    return expect(delivery).toHaveBeenCalledWith(
      expect.objectContaining({
        type: "telegram-auth-result",
        status: "linked",
      }),
      callback.origin,
    );
  });
  context.mocks.browser.message(
    { ...envelope, type: "telegram-auth-ack", stage: "result" },
    source,
  );
  await within(getIntegrationCard("Telegram")).findByText("Connected (@alice)");
  expect(
    within(getIntegrationCard("Telegram")).queryByText("Connect"),
  ).not.toBeInTheDocument();
  expect(location.pathname).toBe("/works");
});

test("integrations-hub-status-007 the prefilled Messages link and QR lead to the phone that becomes linked", async () => {
  const number = "+19039853128";
  const code = "74290618";
  const user = userEvent.setup({ delay: null });
  context.mocks.data.agentPhoneIntegration({
    linked: false,
    agentPhoneNumber: number,
    configured: true,
  });
  context.mocks.api(
    integrationsAgentPhoneContract.createLinkCode,
    ({ respond }) => {
      return respond(200, {
        code,
        expiresAt: new Date(now() + 600_000).toISOString(),
      });
    },
  );
  const clipboard = context.mocks.browser.clipboardWriteText();
  await setupIntegrationsPage(context);
  await screen.findByText("Phone");
  click(
    await findFastControl("button", /Connect/i, getIntegrationCard("Phone")),
  );
  const dialog = await screen.findByRole("dialog");
  const body = within(dialog);
  await body.findByText(code);
  for (const copy of [
    "Scan with your camera, then send the prefilled code.",
    "Use iMessage when possible. SMS and MMS replies may not arrive reliably.",
    "Expires in 10 minutes",
    "+1 (903) 985-3128",
  ]) {
    expect(dialog).toHaveTextContent(copy);
  }
  const href = "sms:" + number + "?body=" + code;
  expect(
    body.getByLabelText("Scan to open Messages with the connection code ready"),
  ).toHaveAttribute("data-sms-href", href);
  expect(body.getByText("Open Messages").closest("a")).toHaveAttribute(
    "href",
    href,
  );
  expect(dialog).not.toHaveTextContent("+1,000");
  const target = body.getByText(code);
  await user.pointer([
    { target, offset: 0, keys: "[MouseLeft>]" },
    { target, offset: 4 },
    "[/MouseLeft]",
  ]);
  expect(document.getSelection()?.toString()).toBe(code.slice(0, 4));
  expect(clipboard.writes).toStrictEqual([]);
  await user.click(
    await findFastControl("button", /Copy connection code/, dialog),
  );
  await screen.findByText("Connection code copied");
  click(await findFastControl("button", /Copy .*903/, dialog));
  await screen.findByText("Phone number copied");
  expect(clipboard.writes).toStrictEqual([code, number]);
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    configured: true,
    phoneHandle: "+15555550123",
    agentPhoneNumber: number,
  });
  context.mocks.ably.trigger("agentphone:changed");
  await within(getIntegrationCard("Phone")).findByText(/15555550123/);
  expect(dialog).not.toBeInTheDocument();
});

const SLACK_INSTALL_URL = "https://slack.com/oauth/v2/authorize?client_id=okou";

function findButton(
  name: string,
  container: ParentNode,
): HTMLElement | undefined {
  return queryAllByRoleFast("button", container).find((candidate) => {
    return (
      candidate.textContent?.trim() === name ||
      candidate.getAttribute("aria-label") === name
    );
  });
}

function slackCard(): HTMLElement {
  const card = [
    ...document.querySelectorAll<HTMLElement>('[data-slot="integration-card"]'),
  ].find((candidate) => {
    return candidate.textContent?.includes("Slack");
  });
  if (!card) {
    throw new Error("Expected the Slack card");
  }
  return card;
}

test("slack uninstall keeps confirmation while pending and recovers after failure", async () => {
  const server = { installed: true };
  context.mocks.api(integrationsSlackContract.getStatus, ({ respond }) => {
    return respond(200, {
      isConnected: server.installed,
      isInstalled: server.installed,
      isAdmin: true,
      workspaceName: server.installed ? "Acme" : null,
      installUrl: SLACK_INSTALL_URL,
    });
  });
  const firstAttempt = { pending: true };
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    integrationsSlackContract.disconnect,
    async ({ query, respond }) => {
      expect(query.action).toBe("uninstall");
      if (firstAttempt.pending) {
        firstAttempt.pending = false;
        requested.resolve();
        await release.promise;
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Uninstall unavailable" },
        });
      }
      server.installed = false;
      return respond(200, { ok: true });
    },
  );
  await setupPage({ context, path: "/works" });
  const options = await waitFor(() => {
    const found = findButton("More options", slackCard());
    expect(found).toBeDefined();
    return found as HTMLElement;
  });
  click(options);
  // The card's options open as a popover of actions.
  const uninstallItem = await waitFor(() => {
    const item = findButton("Uninstall", document.body);
    expect(item).toBeDefined();
    return item as HTMLElement;
  });
  click(uninstallItem);
  const dialog = await screen.findByRole("dialog", {
    name: "Uninstall Slack integration?",
  });
  const user = userEvent.setup({ delay: null });

  click(findButton("Uninstall", dialog) as HTMLElement);
  await requested.promise;

  await waitFor(() => {
    expect(findButton("Uninstalling…", dialog)).toBeDisabled();
  });
  expect(findButton("Cancel", dialog)).toBeDisabled();
  await user.keyboard("{Escape}");
  expect(dialog).toBeInTheDocument();

  release.resolve();

  await expect(
    screen.findByText("Uninstall unavailable"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(findButton("Uninstall", dialog)).toBeEnabled();
  });

  click(findButton("Uninstall", dialog) as HTMLElement);

  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(getAction("button", "Connect", slackCard())).toBeEnabled();
  });
});

test("works cards invert monochrome static icons in dark mode and scale Slack padding", async () => {
  await setupIntegrationsPage(context);

  const githubImg = getIntegrationCard("GitHub").querySelector("img");
  const teamsImg = getIntegrationCard("Microsoft Teams").querySelector("img");
  const slackImg = getIntegrationCard("Slack").querySelector("img");

  expect(githubImg).toHaveClass("dark:invert");
  expect(teamsImg).not.toHaveClass("dark:invert");
  expect(slackImg).not.toHaveClass("dark:invert");
  expect(slackImg).toHaveStyle({ transform: "scale(2.2)" });
});

const discordSettingsPath = "/settings/discord";

function visitDiscordSettings(path: string) {
  return setupPage({ context, path, auth: harbor.auth });
}

test.each([
  ["discord-connect-page-001", "Join new server", "/install"],
  ["discord-connect-page-003", "Connect", ""],
] as const)(
  "%s authorizes the requested server and lands on its verified settings",
  async (_id, action, suffix) => {
    const install = suffix === "/install";
    const service = authorizationService(
      context,
      {
        guildId: harbor.guild,
        ...(install ? { flow: "install" as const } : {}),
      },
      install
        ? {
            isConnected: true,
            guildId: harbor.previousGuild,
            guildName: "Old workshop",
          }
        : {},
    );
    const tab = browserPeer(context);
    context.mocks.browser.open(tab);
    const delivered = vi.spyOn(tab, "postMessage");
    await visitDiscordSettings(
      discordSettingsPath + suffix + "?guild_id=" + harbor.guild,
    );
    click(await findAction("button", action));
    await service.checking.promise;
    expect(tab.location.href).toBe(authorizeUrl);
    context.mocks.browser.message(
      { type: "discord-oauth-ready", state: consentState },
      { source: tab, origin: location.origin },
    );
    service.approve();
    service.release.resolve();
    await expect(
      screen.findByText("Connected to Discord"),
    ).resolves.toBeInTheDocument();
    const discordLink = await findAction("link", "Open Discord");
    expect(discordLink).toHaveAttribute("data-mac-app-link");
    expect(discordLink).toHaveAttribute(
      "href",
      "discord://-/channels/" + harbor.guild,
    );
    await waitFor(() => {
      return expect(location.pathname).toBe(discordSettingsPath);
    });
    expect(new URL(location.href).searchParams.get("status")).toBe("connected");
    expect(new URL(location.href).searchParams.get("guild_id")).toBe(
      harbor.guild,
    );
    expect(delivered).toHaveBeenCalledWith(
      {
        type: "discord-oauth-result",
        state: consentState,
        status: "connected",
      },
      location.origin,
    );
    expect(tab.closed).toBeFalsy();
  },
);

test("discord-connect-page-005 the consent page discards the previous server on completion", async () => {
  let guild: string = harbor.previousGuild;
  statusService(context, () => {
    return {
      isConnected: true,
      guildId: guild,
      guildName: "Session guild",
    };
  });
  watchApproval(context);
  const finish = consentOpener(context);
  await visitDiscordSettings(
    discordSettingsPath + "?status=pending" + consentFragment,
  );
  expect(screen.getByText("Checking account status...")).toBeInTheDocument();
  guild = harbor.guild;
  finish("connected");
  await expect(findAction("link", "Open Discord")).resolves.toHaveAttribute(
    "href",
    "discord://-/channels/" + guild,
  );
  expect(screen.getByText("Connected to Discord")).toBeInTheDocument();
  expect(location.pathname).toBe(discordSettingsPath);
  expect(location.hash).toBe("");
});

test.each([
  ["discord-connect-page-010", "connected", "Connected to Discord", "error"],
  ["discord-connect-page-012", "error", "Connection failed", "connected"],
] as const)(
  "%s keeps the result received before the approval response",
  async (_id, first, title, later) => {
    statusService(context, () => {
      return {
        isConnected: true,
        guildId: harbor.guild,
      };
    });
    const gate = context.mocks.deferred<void>();
    const verifying = watchApproval(context, gate.promise);
    const finish = consentOpener(context);
    const page = await startPage({
      context,
      path: discordSettingsPath + "?status=pending" + consentFragment,
      auth: harbor.auth,
    });
    await verifying.promise;
    finish(first);
    await expect(screen.findByText(title)).resolves.toBeInTheDocument();
    gate.resolve();
    await page.ready;
    act(() => {
      finish(later);
    });
    expect(screen.getByText(title)).toBeInTheDocument();
    expect(new URL(location.href).searchParams.get("status")).toBe(first);
    expect(queryAction("button", "Connect")).toBeNull();
    expect(
      queryBootstrapSkeleton()?.getAttribute("aria-hidden") ?? "true",
    ).toBe("true");
  },
);

test("discord-connect-page-014 a connection claim cannot override the disconnected account", async () => {
  statusService(context, () => {
    return {};
  });
  await visitDiscordSettings(
    discordSettingsPath + "?status=connected&workspace=Unverified+outpost",
  );
  expect(screen.getByText("Connect to Discord")).toBeInTheDocument();
  await expect(findAction("button", "Connect")).resolves.toBeEnabled();
  expect(queryAction("link", "Open Discord")).toBeNull();
  expect(screen.queryByText(/Unverified outpost/u)).toBeNull();
});

test("discord-connect-page-015 the success action uses the verified guild instead of the URL label", async () => {
  statusService(context, () => {
    return { isConnected: true, guildId: harbor.guild };
  });
  await visitDiscordSettings(
    discordSettingsPath + "?status=connected&workspace=Unverified+outpost",
  );
  expect(screen.getByText("Connected to Discord")).toBeInTheDocument();
  await expect(findAction("link", "Open Discord")).resolves.toHaveAttribute(
    "href",
    "discord://-/channels/" + harbor.guild,
  );
  expect(screen.queryByText(/Unverified outpost/u)).toBeNull();
});

test("discord-connect-page-016 a blocked popup leaves an actionable error on Discord settings", async () => {
  statusService(context, () => {
    return {};
  });
  context.mocks.browser.open(null);
  await visitDiscordSettings(discordSettingsPath);
  click(await findAction("button", "Connect"));
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "The Discord authorization popup was blocked.",
  );
  expect(queryAction("link", "Open Discord")).toBeNull();
});

test("discord-connect-page-019 verification failure survives the consent window closing", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const tab = browserPeer(context);
  context.mocks.browser.open(tab);
  const service = authorizationService(context, {});
  await visitDiscordSettings(discordSettingsPath);
  click(await findAction("button", "Connect"));
  await service.checking.promise;
  tab.close();
  service.fail("forbidden");
  service.release.resolve();
  await expect(
    screen.findByText("Discord authorization could not be completed."),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Harbor could not verify this identity"),
  ).resolves.toBeInTheDocument();
  expect(queryAction("link", "Open Discord")).toBeNull();
  expect(screen.queryByText("Connected to Discord")).toBeNull();
  await waitFor(() => {
    return expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({
          message: "Harbor could not verify this identity",
          expected: false,
          code: "FORBIDDEN",
          status: 403,
        }),
      }),
    );
  });
});

test.each([
  ["discord-connect-page-022", false],
  ["discord-connect-page-024", true],
] as const)(
  "%s offers Connect after loading available Discord settings",
  async (_id, hinted) => {
    statusService(context, () => {
      return {
        guildId: hinted ? harbor.previousGuild : null,
        isAdmin: false,
      };
    });
    await visitDiscordSettings(
      discordSettingsPath + (hinted ? "?guild_id=" + harbor.guild : ""),
    );
    await expect(findAction("button", "Connect")).resolves.toBeEnabled();
  },
);

test("discord-connect-page-023 a forbidden status exposes the Works recovery link", async () => {
  context.mocks.api(integrationsDiscordContract.getStatus, ({ respond }) => {
    return respond(403, {
      error: { code: "FORBIDDEN", message: "Workspace membership expired" },
    });
  });
  const page = await startPage({
    context,
    path: discordSettingsPath,
    auth: harbor.auth,
  });
  await page.content;
  await expect(
    screen.findByText("Connection failed"),
  ).resolves.toBeInTheDocument();
  await expect(findAction("link", "Back to settings")).resolves.toHaveAttribute(
    "href",
    "/works",
  );
  expect(queryAction("button", "Connect")).toBeNull();
});

test("discord-connect-page-025 a malformed server link asks the user to return to Discord", async () => {
  statusService(context, () => {
    return {};
  });
  await visitDiscordSettings(discordSettingsPath + "?guild_id=broken-link");
  await expect(
    screen.findByText(
      "This Discord connection link is invalid. Open a new link from Discord.",
    ),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Connect")).toBeNull();
});

test("discord-oauth-compatibility-001 approving and closing consent connects the original Works card", async () => {
  const tab = browserPeer(context);
  context.mocks.browser.open(tab);
  const service = authorizationService(context, {});
  service.release.resolve();
  await setupPage({ context, path: "/works", auth: harbor.auth });
  const card = getIntegrationCard("Discord");
  click(await findAction("button", "Connect", card));
  await service.pending.promise;
  expect(tab.location.href).toBe(authorizeUrl);
  service.approve();
  tab.close();
  await waitFor(() => {
    return expect(within(card).getByText("Connected")).toBeInTheDocument();
  });
  expect(location.pathname).toBe("/works");
  expect(tab.closed).toBeTruthy();
  expect(tab.location.href).toBe(authorizeUrl);
});

test("discord-oauth-compatibility-002 a ready consent tab receives the matching result once after Works connects", async () => {
  const tab = browserPeer(context);
  context.mocks.browser.open(tab);
  const delivery = vi.spyOn(tab, "postMessage");
  const service = authorizationService(context, {});
  service.release.resolve();
  await setupPage({ context, path: "/works", auth: harbor.auth });
  const card = getIntegrationCard("Discord");
  click(await findAction("button", "Connect", card));
  await service.pending.promise;
  expect(tab.location.href).toBe(authorizeUrl);
  service.approve();
  await waitFor(() => {
    return expect(within(card).getByText("Connected")).toBeInTheDocument();
  });
  const ready = { type: "discord-oauth-ready", state: consentState };
  context.mocks.browser.message(ready, {
    origin: location.origin,
    source: tab,
  });
  context.mocks.browser.message(ready, {
    origin: location.origin,
    source: tab,
  });
  expect(delivery.mock.calls).toStrictEqual([
    [
      {
        type: "discord-oauth-result",
        state: consentState,
        status: "connected",
      },
      location.origin,
    ],
  ]);
  expect(tab.location.href).toBe(authorizeUrl);
  expect(location.pathname).toBe("/works");
});

test.each([
  ["discord-oauth-compatibility-003", "/works"],
  ["discord-oauth-compatibility-004", "/settings/discord"],
] as const)(
  "%s recovers a pending response delivered after consent closes",
  async (_id, path) => {
    const telemetry = context.mocks.sentry();
    initSentry();
    const service = authorizationService(context, {});
    const tab = browserPeer(context);
    context.mocks.browser.open(tab);
    await setupPage({ context, path, auth: harbor.auth });
    const surface =
      path === "/works" ? getIntegrationCard("Discord") : document.body;
    click(await findAction("button", "Connect", surface));
    await service.checking.promise;
    expect(tab.location.href).toBe(authorizeUrl);
    service.approve();
    tab.close();
    service.release.resolve();
    const confirmation =
      path === "/works" ? /^Connected\b/u : "Connected to Discord";
    await expect(
      within(surface).findByText(confirmation),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      return expect(new URL(location.href).searchParams.get("status")).toBe(
        path === "/works" ? null : "connected",
      );
    });
    expect(location.pathname).toBe(path);
    expect(tab.closed).toBeTruthy();
    expect(
      screen.queryByText("Discord authorization was cancelled."),
    ).toBeNull();
    expect(telemetry.reports).toStrictEqual([]);
  },
);

test("discord-oauth-compatibility-005 a callback without an opener discards the proof without redeeming it", async () => {
  vi.stubGlobal("opener", null);
  const approval = watchApproval(context);
  statusService(context, () => {
    return {};
  });
  await setupPage({
    context,
    auth: harbor.auth,
    path: "/settings/discord?status=pending" + consentFragment,
  });
  expect(
    screen.getByText("This authorization was interrupted or refreshed."),
  ).toBeInTheDocument();
  expect(location.hash).toBe("");
  expect(queryAction("link", "Open Discord")).toBeNull();
  expect(approval.settled()).toBeFalsy();
});

test("discord-oauth-compatibility-008 the first matching completion settles the consent page", async () => {
  statusService(context, () => {
    return { isConnected: true, guildId: harbor.guild };
  });
  const receipt = watchApproval(context);
  const finish = consentOpener(context);
  await setupPage({
    context,
    path: "/settings/discord?status=pending" + consentFragment,
    auth: harbor.auth,
  });
  await receipt.promise;
  finish("connected");
  finish("error");
  await expect(
    screen.findByText("Connected to Discord"),
  ).resolves.toBeInTheDocument();
  expect(new URL(location.href).searchParams.get("status")).toBe("connected");
});

test("discord-oauth-compatibility-014 leaving a failed installation closes the original consent popup", async () => {
  const tab = browserPeer(context);
  context.mocks.browser.open(tab);
  const service = authorizationService(
    context,
    { guildId: harbor.guild, flow: "install" },
    { isConnected: true, guildId: harbor.previousGuild },
  );
  await setupPage({
    context,
    path: "/settings/discord/install?guild_id=" + harbor.guild,
    auth: harbor.auth,
  });
  click(await findAction("button", "Join new server"));
  await service.checking.promise;
  service.approve();
  service.fail("conflict");
  service.release.resolve();
  await expect(
    screen.findByText("Disconnect the existing Discord identity first"),
  ).resolves.toBeInTheDocument();
  expect(queryAction("link", "Open Discord")).toBeNull();
  expect(tab.closed).toBeFalsy();
  expect(tab.location.href).toBe(authorizeUrl);
  click(await findAction("link", "Back to settings"));
  await screen.findByText("Microsoft Teams");
  expect(location.pathname).toBe("/works");
  expect(tab.closed).toBeTruthy();
});

test("discord-oauth-compatibility-007 Losing the original Discord window after approval leaves the cleaned consent page interrupted", async () => {
  const origin = browserPeer(context);
  vi.stubGlobal("opener", origin);
  const finish = context.mocks.deferred<void>();
  const accepted = watchApproval(context, finish.promise);
  statusService(context, () => {
    return {};
  });
  const opening = await startPage({
    context,
    auth: harbor.auth,
    path: "/settings/discord?status=pending" + consentFragment,
  });
  await accepted.promise;
  expect(location.hash).toBe("");
  origin.close();
  finish.resolve();
  await opening.ready;
  await expect(
    screen.findByText("This authorization was interrupted or refreshed."),
  ).resolves.toBeVisible();
  expect(queryAction("link", "Open Discord")).toBeNull();
});

test("discord-source-presentation-001 message sources distinguish a guild, a direct message and an unlinked origin", async () => {
  const threadId = crypto.randomUUID();
  const sources = [
    ["Quay meeting", "https://discord.com/channels/937615/862473/606147"],
    ["Private note", "https://discord.com/channels/@me/778911/337685"],
    ["Offline relay", null],
  ] as const;
  mockChatLifecycle(context, {
    threadId,
    chatEvents: sources.map(([text, href], index) => {
      return {
        role: "user",
        content: text,
        createdAt: new Date(Date.UTC(2026, 3, 10, 12, index)).toISOString(),
        userMessage: {
          version: 1,
          parts: [
            { type: "source", kind: "discord", ...(href ? { href } : {}) },
            { type: "text", text },
          ],
        },
      };
    }),
  });
  await setupPage({ context, path: "/chat/" + threadId });
  await screen.findByText("Offline relay");
  const sourceLink = (text: string) => {
    const message = screen
      .getByText(text)
      .closest<HTMLElement>("[data-chat-scroll-anchor-event-id]");
    if (!message) {
      throw new Error("Missing message row for " + text);
    }
    return within(message).getByText("Discord", { exact: true }).closest("a");
  };
  expect(sourceLink("Offline relay")).toBeNull();
  for (const [text, href] of [sources[0], sources[1]]) {
    const link = sourceLink(text);
    expect(link).toHaveAttribute("href", href);
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
  }
});

function feishuMessageLink(provider: string) {
  const signed = {
    installationId: crypto.randomUUID(),
    openId: provider + "-member-24",
    chatId: provider + "-group-7",
    sig: "proof+17/=",
    ts: 1_780_000_123,
  };
  const path =
    "/settings/" +
    provider +
    "?" +
    new URLSearchParams({
      connect: "account",
      ...signed,
      ts: String(signed.ts),
    });
  return { path, signed };
}

test("feishu-connect-flow-001 signing in preserves the entire signed message link", async () => {
  const { path } = feishuMessageLink("feishu");
  await startPage({ context, path, auth: null, host: "app.okou.ai" });
  await waitFor(() => {
    return expect(location.pathname).toBe("/sign-in");
  });
  expect(new URL(location.href).searchParams.get("redirect_url")).toBe(
    new URL(path, "https://app.okou.ai").href,
  );
});

test.each([
  ["feishu-connect-flow-002", "feishu", "applink.feishu.cn"],
  ["feishu-connect-flow-009", "lark", "applink.larksuite.com"],
] as const)(
  "%s connects the signed message identity with the integration disabled",
  async (_id, provider, host) => {
    const { path, signed } = feishuMessageLink(provider);
    const target = "https://" + host + "/client/chat/open?id=crew-17";
    const browser = context.mocks.browser.locationAssign();
    const submissions: unknown[] = [];
    context.mocks.api(
      feishuBrowserConnectContract.connectFromApp,
      ({ body, request, respond }) => {
        submissions.push({
          body,
          bearer: request.headers.get("authorization"),
        });
        return respond(200, {
          success: true,
          botName: "Survey",
          openUrl: target,
        });
      },
    );
    await startPage({
      context,
      path,
      auth: {
        user: { id: "shore-" + provider, fullName: "Shore member" },
        session: { token: provider + "-session" },
      },
      featureSwitches: {
        [FeatureSwitchKey.FeishuIntegration]: false,
        [FeatureSwitchKey.LarkIntegration]: false,
      },
    });
    await waitFor(() => {
      return expect(browser.calls).toContain(target);
    });
    expect(submissions).toContainEqual({
      body: signed,
      bearer: "Bearer " + provider + "-session",
    });
  },
);

test.each([
  ["feishu-connect-flow-003", "Feishu", "expired"],
  ["feishu-connect-flow-004", "Feishu", "incomplete"],
  ["feishu-connect-flow-011", "Lark", "incomplete"],
] as const)(
  "%s recovers an unusable message link in the originating provider",
  async (_id, brand, reason) => {
    const provider = brand.toLowerCase();
    const path =
      reason === "expired"
        ? feishuMessageLink(provider).path
        : "/settings/" + provider + "?connect=account";
    context.mocks.api(
      feishuBrowserConnectContract.connectFromApp,
      ({ respond }) => {
        return respond(400, {
          error: {
            code: "FEISHU_CONNECT_LINK_INVALID",
            message: "Expired signature",
          },
        });
      },
    );
    await setupPage({ context, path });
    await expect(
      screen.findByText("Connection failed"),
    ).resolves.toBeInTheDocument();
    expect(
      screen.getByText(
        "This connection link is invalid or has expired. Return to " +
          brand +
          " and message the bot for a new link.",
      ),
    ).toBeVisible();
    await expect(
      findAction("link", "Back to settings"),
    ).resolves.toHaveAttribute("href", "/works");
  },
);

test.each([
  ["feishu-setup-guide-003", "feishu"],
  ["feishu-setup-guide-004", "lark"],
] as const)(
  "%s reviews the scope reference and resets the selected screenshot on step changes",
  async (_id, provider) => {
    const bot = installation(provider);
    botWorkspace(context, provider, true, () => {
      return [bot];
    });
    await visitProvider(
      context,
      provider,
      "/settings/" + provider + "/setup/" + bot.id,
    );
    click(await findAction("button", "Create app"));
    const isLark = provider === "lark";
    await expect(
      screen.findByAltText(
        isLark ? /^Lark app creation form/u : /^Feishu app creation form/u,
      ),
    ).resolves.toHaveAttribute(
      "src",
      isLark
        ? platformLarkCreateAppForAgentImg
        : platformFeishuCreateEnterpriseCustomAppImg,
    );
    click(await findAction("button", "Permissions"));
    const menuImage =
      /^Feishu Permissions & Scopes page with the Batch import\/export scopes menu highlighted/u;
    await expect(screen.findByAltText(menuImage)).resolves.toHaveAttribute(
      "src",
      platformFeishuPermissionsScopesBatchImportMenuImg,
    );
    click(await screen.findByText("2. Paste the JSON and review new scopes"));
    await expect(
      screen.findByAltText(
        /dialog with the imported JSON and review button highlighted/u,
      ),
    ).resolves.toHaveAttribute(
      "src",
      platformFeishuPermissionsScopesBatchImportReviewImg,
    );
    click(screen.getByText("View permission JSON"));
    const block = screen.getByText(/"scopes"\s*:/u, { selector: "code" });
    expect(block).toBeVisible();
    const scopes = JSON.parse(block.textContent ?? "null") as {
      scopes: { tenant: string[]; user: string[] };
    };
    expect(scopes.scopes.tenant).toContain("im:message:readonly");
    expect(scopes.scopes.user).toContain("offline_access");
    click(await findAction("button", "Next"));
    await expect(
      screen.findByText("Configure event delivery"),
    ).resolves.toBeInTheDocument();
    await expect(
      screen.findByAltText(
        /Event Configuration screen with the subscription mode edit control highlighted/u,
      ),
    ).resolves.toHaveAttribute("src", platformFeishuEventSubscriptionModeImg);
    click(await findAction("button", "Permissions"));
    await expect(screen.findByAltText(menuImage)).resolves.toHaveAttribute(
      "src",
      platformFeishuPermissionsScopesBatchImportMenuImg,
    );
  },
);

test("feishu-setup-guide-005 a member opening setup gets the workspace administrator and account connection guidance", async () => {
  botWorkspace(context, "feishu", false, () => {
    return [];
  });
  await visitProvider(context, "feishu", "/settings/feishu/setup", "member");
  await expect(
    screen.findByText(
      "An organization admin must configure the app. You can connect your own account from the Feishu bot list after setup is complete.",
    ),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Next")).toBeNull();
});

test.each(["feishu", "lark"] as const)(
  "%s keeps both edited credentials when the member returns from the enlarged setup image",
  async (provider) => {
    botWorkspace(context, provider, true, () => {
      return [];
    });
    await visitProvider(context, provider, "/settings/" + provider + "/setup");
    click(await findAction("button", "Next"));
    const appId = await screen.findByLabelText("App ID");
    const secret = await screen.findByLabelText("App Secret");
    await fill(appId, "cli_inshore");
    await fill(secret, "demo_secret_inshore");
    click(await findAction("button", "Show App Secret"));
    expect(secret).toHaveAttribute("type", "text");
    click(await findAction("button", "View setup reference"));
    const stage = await screen.findByRole("region", {
      name: "Setup reference",
    });
    const level = within(stage).getByTestId("feishu-guide-image-zoom-level");
    const initial = level.textContent;
    click(await findAction("button", "Zoom in", stage));
    expect(level.textContent).not.toBe(initial);
    await userEvent.keyboard("{Escape}");
    click(await findAction("button", "Back to fields", stage));
    expect(appId).toHaveValue("cli_inshore");
    expect(secret).toHaveValue("demo_secret_inshore");
    const listName = provider === "feishu" ? "Feishu bots" : "Lark bots";
    click(await findAction("link", listName));
    click(await findAction("link", "Add bot"));
    click(await findAction("button", "Next"));
    const nextSecret = await screen.findByLabelText("App Secret");
    expect(nextSecret).toHaveValue("");
    expect(nextSecret).toHaveAttribute("type", "password");
  },
);

const incompleteOnboarding = Object.freeze({
  needsOnboarding: true,
  onboardingComplete: false,
  isAdmin: true,
  hasOrg: true,
});
const onboardingPrompt = "Onboarding prompt";

test.each([
  ["integration-onboarding-001", "/works?discord=pending" + consentFragment],
  ["integration-onboarding-007", "/settings/discord?status=pending"],
] as const)(
  "%s keeps the interrupted callback on Discord settings for an unfinished workspace",
  async (_id, path) => {
    context.mocks.data.onboardingStatus(incompleteOnboarding);
    statusService(context, () => {
      return {};
    });
    await setupPage({ context, path, auth: harbor.auth });
    await expect(
      screen.findByText("This authorization was interrupted or refreshed."),
    ).resolves.toBeInTheDocument();
    expect(screen.getByText("Connection failed")).toBeInTheDocument();
    await expect(
      findAction("link", "Back to settings"),
    ).resolves.toHaveAttribute("href", "/works");
    expect(location.pathname).toBe("/settings/discord");
    expect(location.hash).toBe("");
    expect(screen.queryByLabelText(onboardingPrompt)).toBeNull();
  },
);

test("integration-onboarding-004 a browser navigation to the legacy callback takes precedence over pending onboarding", async () => {
  const lookup = context.mocks.deferred<void>();
  const answer = context.mocks.deferred<void>();
  context.mocks.api(onboardingStatusContract.getStatus, async ({ respond }) => {
    if (!lookup.settled()) {
      lookup.resolve();
    }
    await answer.promise;
    return respond(200, incompleteOnboarding);
  });
  statusService(context, () => {
    return {};
  });
  const page = await startPage({ context, path: "/works", auth: harbor.auth });
  await lookup.promise;
  history.pushState(null, "", "/works?discord=pending");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await expect(
    screen.findByText("This authorization was interrupted or refreshed."),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/settings/discord");
  answer.resolve();
  await page.ready;
  expect(location.pathname).toBe("/settings/discord");
  expect(screen.queryByLabelText(onboardingPrompt)).toBeNull();
});

test("integration-onboarding-005 an unrelated Works prompt enters the unfinished workspace onboarding", async () => {
  context.mocks.data.onboardingStatus(incompleteOnboarding);
  await setupPage({
    context,
    path: "/works?prompt=choose+an+output",
    auth: harbor.auth,
  });
  await waitFor(() => {
    return expect(location.pathname).toBe("/onboarding");
  });
  await expect(screen.findByLabelText(onboardingPrompt)).resolves.toHaveValue(
    "choose an output",
  );
});

const slackHost = "app.okou.ai";
const slackSettingsPath = "/settings/slack";
const slackInstallUrl =
  "https://slack-install.example.test/start?workspace=bay";
const slackReconnectUrl =
  "https://slack-install.example.test/permissions?workspace=bay";
const slackWorkspaceName = "Actual workspace";
const slackMissingStatus = {
  isAdmin: true,
  isConnected: false,
  isInstalled: false,
  installUrl: slackInstallUrl,
} as const;
const slackConnectedStatus = {
  isAdmin: true,
  isConnected: true,
  isInstalled: true,
  workspaceName: slackWorkspaceName,
} as const;

function mockSlackOrganization(status: SlackOrgStatus) {
  context.mocks.http.get("https://slack-install.example.test/*", () => {
    return new Response("Local installation page");
  });
  context.mocks.api(integrationsSlackContract.getStatus, ({ respond }) => {
    return respond(200, status);
  });
}

function slackPageOptions(path: string) {
  return {
    context,
    host: slackHost,
    path,
  };
}

async function followSlackWeb(label: string, expected: string) {
  click(screen.getByText(label, { selector: "a" }));
  await waitFor(() => {
    expect(location.href).toBe(expected);
  });
}

test("slack-connect-page-001 An admin at the bare settings URL can start installation without launching Slack", async () => {
  const slack = externalProtocolHandler("slack:");
  mockSlackOrganization(slackMissingStatus);
  await setupPage(slackPageOptions(slackSettingsPath));
  await screen.findByText("Install to Slack");
  expect(screen.queryByText("Slack is connected")).not.toBeInTheDocument();
  expect(location.href).toBe("https://" + slackHost + slackSettingsPath);
  expect(slack).toStrictEqual([]);
  await followSlackWeb("Install to Slack", slackInstallUrl);
});

test.each([
  ["005", ""],
  ["006", "?status=connected"],
  ["007", "?updated=1"],
])(
  "slack-connect-page-%s Confirmed membership with '%s' launches once on entry and leaves manual launch available after focus",
  async (_id, query) => {
    mockSlackOrganization(slackConnectedStatus);
    const slack = externalProtocolHandler("slack:");
    await setupPage(slackPageOptions(slackSettingsPath + query));
    await screen.findByRole("heading", { name: "Slack is connected" });
    expect(slack).toStrictEqual(["slack://open"]);
    window.dispatchEvent(new Event("focus"));
    expect(slack).toStrictEqual(["slack://open"]);
    click(screen.getByText("Open Slack", { selector: "a" }));
    expect(slack).toStrictEqual(["slack://open", "slack://open"]);
  },
);

test("Mac chat waits for Open Slack even when the workspace is already connected", async () => {
  desktop();
  mockSlackOrganization(slackConnectedStatus);
  const slack = externalProtocolHandler("slack:");
  await setupPage(slackPageOptions(slackSettingsPath));
  const link = await findAction("link", "Open Slack");
  expect(slack).toStrictEqual([]);
  expect(link).toHaveAttribute("data-mac-app-link");
  click(link);
  expect(slack).toStrictEqual(["slack://open"]);
});

test("slack-connect-page-010 A linked identity can install its missing workspace bot", async () => {
  externalProtocolHandler("slack:");
  mockSlackOrganization({
    ...slackMissingStatus,
    isConnected: true,
    workspaceName: slackWorkspaceName,
  });
  await setupPage(slackPageOptions(slackSettingsPath));
  await expect(
    screen.findByRole("heading", { name: "Slack is connected" }),
  ).resolves.toBeInTheDocument();
  await followSlackWeb("Install to Slack", slackInstallUrl);
});

test("slack-connect-page-011 Denial leaves the verified workspace available for manual launch and permission repair", async () => {
  const slack = externalProtocolHandler("slack:");
  mockSlackOrganization({
    ...slackConnectedStatus,
    scopeMismatch: true,
    reinstallUrl: slackReconnectUrl,
  });
  await setupPage(
    slackPageOptions(
      slackSettingsPath + "?error=access_denied&workspace=NotTheWorkspace",
    ),
  );
  await expect(
    screen.findByRole("heading", { name: "Slack is connected" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText("You're connected to Actual workspace.", { exact: false }),
  ).toBeInTheDocument();
  expect(screen.queryByText(/NotTheWorkspace/u)).not.toBeInTheDocument();
  expect(screen.getByRole("alert")).toHaveTextContent(
    "Slack authorization was not completed",
  );
  expect(slack).toStrictEqual([]);
  click(screen.getByText("Open Slack", { selector: "a" }));
  expect(slack).toStrictEqual(["slack://open"]);
  await followSlackWeb("Update Slack permissions", slackReconnectUrl);
});

test.each([
  ["012", "/?tab=works&updated=1"],
  ["015", "/slack/failed?error=access_denied"],
])(
  "slack-connect-page-%s Returning to %s with onboarding unfinished still reaches Slack installation",
  async (_id, entry) => {
    context.mocks.data.onboardingStatus({
      needsOnboarding: true,
      onboardingComplete: false,
    });
    mockSlackOrganization(slackMissingStatus);
    await setupPage(slackPageOptions(entry));
    await screen.findByText("Install to Slack");
    expect(location.pathname).toBe(slackSettingsPath);
    await followSlackWeb("Install to Slack", slackInstallUrl);
  },
);

test("slack-connect-page-016 A confirmed mismatch requires a choice even when the URL claims success", async () => {
  const slack = externalProtocolHandler("slack:");
  context.mocks.api(
    slackConnectContract.getLinkStatus,
    ({ query, respond }) => {
      return respond(200, {
        isConnected: true,
        isAdmin: false,
        linkStatus: {
          kind: "slack_account_mismatch",
          currentSlackUserId: "U_CURRENT",
          requestedSlackUserId: query.slackUserId,
        },
      });
    },
  );
  await setupPage(
    slackPageOptions(
      slackSettingsPath + "?status=connected&w=T_ACTUAL&u=U_REQUESTED",
    ),
  );
  await expect(
    screen.findByText("Switch to U_REQUESTED", { selector: "button" }),
  ).resolves.toBeEnabled();
  expect(location.pathname).toBe(slackSettingsPath);
  expect(slack).toStrictEqual([]);
  click(screen.getByText("Keep U_CURRENT", { selector: "a" }));
  await waitFor(() => {
    expect(location.pathname).toBe("/works");
  });
});

test("slack-connect-page-017 The verified workspace returns to its originating channel on automatic and manual launch", async () => {
  const slack = externalProtocolHandler("slack:");
  context.mocks.api(
    slackConnectContract.getLinkStatus,
    ({ query, respond }) => {
      expect(query).toMatchObject({
        workspaceId: "T_ACTUAL",
        slackUserId: "U_SOURCE",
      });
      return respond(200, {
        isConnected: true,
        isAdmin: true,
        workspaceName: slackWorkspaceName,
        linkStatus: { kind: "connected" },
      });
    },
  );
  await setupPage(
    slackPageOptions(
      slackSettingsPath +
        "?workspace=MadeUp&w=T_ACTUAL&u=U_SOURCE&c=C_ORIGIN&t=42.0",
    ),
  );
  await expect(
    screen.findByText("You're connected to Actual workspace.", {
      exact: false,
    }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(slackSettingsPath);
  const channel = "slack://channel?team=T_ACTUAL&id=C_ORIGIN";
  expect(slack).toStrictEqual([channel]);
  click(screen.getByText("Open Slack", { selector: "a" }));
  expect(slack).toStrictEqual([channel, channel]);
});

test("slack-connect-page-019 Finishing the original account's held verification after identity replacement cannot launch Slack", async () => {
  const sdk = context.mocks.clerk();
  const slack = externalProtocolHandler("slack:");
  const held = createDeferredPromise<void>(context.signal);
  const arrived = createDeferredPromise<void>(context.signal);
  context.mocks.api(
    integrationsSlackContract.getStatus,
    async ({ respond }) => {
      arrived.resolve();
      await held.promise;
      return respond(200, slackConnectedStatus);
    },
  );
  const startup = await startPage(slackPageOptions(slackSettingsPath));
  await Promise.all([startup.content, arrived.promise]);
  sdk.user(
    { id: "slack-replacement", fullName: "Rowan West" },
    { id: "replacement-session", token: "local-replacement" },
  );
  sdk.stateChanged();
  held.resolve();
  // The outgoing document's sidebar can be cancelled while Slack verifies its workspace.
  await screen.findByRole("heading", { name: "Slack is connected" });
  expect(slack).toStrictEqual([]);
});

const slackLegacyFailure =
  "?error=access_denied&w=T123&u=U123&c=C123&t=42.0&context=one&context=two#public-context";

test.each([
  [
    "023",
    "/?tab=works&updated=1#public-context",
    "?updated=1#public-context",
    false,
  ],
  [
    "024",
    "/?tab=works&updated=1#public-context",
    "?updated=1#public-context",
    true,
  ],
  ["025", "/slack/failed" + slackLegacyFailure, slackLegacyFailure, false],
] as const)(
  "slack-connect-page-%s The hosted access form for %s carries the full canonical Slack return",
  async (_id, entry, query, member) => {
    const auth = member
      ? {
          user: { id: "slack-first-org", fullName: "Rowan West" },
          organization: { activeOrg: null, members: [] },
        }
      : null;
    await startPage({ ...slackPageOptions(entry), auth });
    const expectedRoute = member
      ? "/sign-in/tasks/choose-organization"
      : "/sign-in";
    await waitFor(() => {
      expect(location.pathname).toBe(expectedRoute);
    });
    const destination = new URL(location.href);
    const returnUrl = "https://" + slackHost + slackSettingsPath + query;
    expect(destination.searchParams.get("redirect_url")).toBe(returnUrl);
    cleanup();
    await setupPage({
      ...slackPageOptions(
        destination.pathname + destination.search + destination.hash,
      ),
      context: createTestRuntime(context),
      auth,
    });
    const signIn = await screen.findByTestId("clerk-sign-in");
    expect(signIn).toBeVisible();
    expect(signIn).toHaveAttribute("data-clerk-force-redirect-url", returnUrl);
  },
);

test.each([
  ["integration-oauth-callback-001", "slack", "slack"],
  ["integration-oauth-callback-002", "microsoft-365", "teams"],
] as const)(
  "%s returns the full provider continuation to sign-in",
  async (_id, slug, integration) => {
    const path =
      "/connectors/" +
      slug +
      "/callback?integration=" +
      integration +
      "&state=workspace%2Bnorth&code=office-19";
    await startPage({ context, auth: null, path, host: "app.okou.ai" });
    await waitFor(() => {
      return expect(location.pathname).toBe("/sign-in");
    });
    expect(new URL(location.href).searchParams.get("redirect_url")).toBe(
      new URL(path, "https://app.okou.ai").href,
    );
  },
);

test("integration-oauth-callback-004 the signed-in Slack callback completes the secure handoff to settings", async () => {
  const release = createDeferredPromise<void>(context.signal);
  const browser = context.mocks.browser.locationAssign();
  const destination = new URL(
    "/settings/slack?connected=marina",
    "https://app.okou.ai",
  ).href;
  context.mocks.api(
    slackOauthCallbackContract.callback,
    async ({ query, request, respond }) => {
      expect(request.headers.get("Authorization")).toBe(
        "Bearer marina-session",
      );
      expect(query).toMatchObject({
        state: "marina-state",
        code: "ticket-52",
        responseMode: "json",
      });
      await release.promise;
      return respond(200, { redirectUrl: destination });
    },
  );
  const page = await startPage({
    context,
    path: "/connectors/slack/callback?integration=slack&code=ticket-52&state=marina-state",
    auth: {
      user: { id: "member-marina", fullName: "Marina Reed" },
      session: { token: "marina-session" },
    },
  });
  await screen.findByRole("heading", { name: "Connecting Slack…" });
  await expect(
    findFastControl("link", "Return to Okou"),
  ).resolves.toHaveAttribute("href", "/");
  release.resolve();
  await waitFor(() => {
    return expect(browser.calls).toContain(destination);
  });
  await page.ready;
});

test("integrations-teams-010 a connected card retains its status during a focus refresh and applies the result", async () => {
  mockTeams(context, {
    isInstalled: true,
    isConnected: true,
    tenantName: "Harbor",
  });
  await setupIntegrationsPage(context);
  const card = getIntegrationCard("Microsoft Teams");
  expect(card).toHaveTextContent("Connected (Harbor)");
  const requested = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  context.mocks.api(teamsConnectContract.getStatus, async ({ respond }) => {
    requested.resolve();
    await release.promise;
    return respond(200, {
      isInstalled: true,
      isConnected: false,
      isAdmin: true,
      linkedAccounts: [],
      pendingInstallation: false,
      tenantId: null,
      tenantName: "Harbor",
      installUrl: null,
      connectUrl: "/api/teams/oauth/connect?flow=connect",
    });
  });
  window.dispatchEvent(new Event("focus"));
  await requested.promise;
  expect(card).toHaveTextContent("Connected (Harbor)");
  release.resolve();
  await waitFor(() => {
    expect(screen.getByTestId("teams-connect-button")).toBeEnabled();
  });
  expect(card).not.toHaveTextContent("Connected (Harbor)");
  expect(location.pathname).toBe("/works");
});

test("integrations-teams-004 the pending organization install opens its install flow and stays on Works", async () => {
  const browser = context.mocks.browser.open();
  const destination =
    "https://api.example.test/api/teams/oauth/connect?flow=install&workspace=shore";
  mockTeams(context, {
    pendingInstallation: true,
    isConnected: false,
    installUrl: destination,
  });
  await setupIntegrationsPage(context);
  const card = getIntegrationCard("Microsoft Teams");
  click(await findAction("button", "Connect", card));
  const popup = browser.calls.find(({ target }) => {
    return target === "_blank";
  });
  const url = new URL(popup?.url ?? "", "https://app.okou.ai");
  expect(url.origin + url.pathname).toBe(
    "https://api.example.test/api/teams/oauth/connect",
  );
  expect(url.searchParams.get("flow")).toBe("install");
  expect(card).not.toHaveTextContent(/\bConnected\b/u);
  expect(location.pathname).toBe("/works");
});

test("integrations-teams-008 a member opens their verified identity connection without an organization installer", async () => {
  const browser = context.mocks.browser.open();
  const target =
    "https://api.example.test/api/teams/oauth/connect?connectState=verified-identity";
  mockTeams(context, {
    isAdmin: false,
    isInstalled: false,
    installUrl: null,
    connectUrl: target,
  });
  await setupIntegrationsPage(context);
  const card = getIntegrationCard("Microsoft Teams");
  click(await findAction("button", "Connect", card));
  const popup = browser.calls.find(({ target: popupTarget }) => {
    return popupTarget === "_blank";
  });
  const url = new URL(popup?.url ?? "", "https://app.okou.ai");
  expect(url.origin + url.pathname).toBe(
    "https://api.example.test/api/teams/oauth/connect",
  );
  expect(url.searchParams.get("connectState")).toBe("verified-identity");
  expect(location.pathname).toBe("/works");
});

test("integrations-teams-005 returning focus recovers only the unavailable Teams card", async () => {
  let available = false;
  context.mocks.api(teamsConnectContract.getStatus, ({ respond }) => {
    return available
      ? respond(200, {
          isInstalled: false,
          isAdmin: true,
          isConnected: false,
          linkedAccounts: [],
          pendingInstallation: false,
          tenantId: null,
          tenantName: null,
          connectUrl: "/api/teams/oauth/connect?flow=connect",
          installUrl: "/api/teams/oauth/connect?flow=install",
        })
      : respond(503, {
          error: {
            code: "UNAVAILABLE",
            message: "Cannot fetch Harbor Teams status",
          },
        });
  });
  const page = await startPage({
    context,
    path: "/works",
  });
  await expect(page.ready).rejects.toThrow(/Cannot fetch|Failed to fetch/i);
  const card = getIntegrationCard("Microsoft Teams");
  expect(card).toHaveTextContent("Unable to check your Teams connection.");
  expect(getIntegrationCard("Slack")).toBeInTheDocument();
  available = true;
  window.dispatchEvent(new Event("focus"));
  await expect(findAction("button", "Connect", card)).resolves.toBeEnabled();
});

test("integrations-teams-006 the preview installation keeps the prompt and access value on the API host", async () => {
  const origin = "https://okou-api-preview-pr-749.vm0.workers.dev";
  mockTeams(context, {
    installUrl: origin + "/api/teams/oauth/connect?flow=install",
  });
  const browser = context.mocks.browser.open();
  await setupPage({
    context,
    host: "pr-749-app.omby.ai",
    path: "/works?prompt=Retain+my+work&x-vercel-protection-bypass=harbor-preview",
  });
  click(
    await findAction(
      "button",
      "Connect",
      getIntegrationCard("Microsoft Teams"),
    ),
  );
  const popup = browser.calls.at(-1);
  expect(popup?.target).toBe("_blank");
  const target = new URL(popup?.url ?? "");
  expect(target.origin).toBe(origin);
  expect(target.searchParams.get("prompt")).toBe("Retain my work");
  expect(target.searchParams.get("x-vercel-protection-bypass")).toBe(
    "harbor-preview",
  );
  expect(location.pathname).toBe("/works");
});

async function setupTeamsFileConsent() {
  mockTeams(context, {
    isInstalled: true,
    isConnected: true,
    isAdmin: false,
    installUrl: null,
    connectUrl: "/api/teams/oauth/connect?connectState=update-files",
  });
  const browser = context.mocks.browser.open();
  await setupIntegrationsPage(context);
  const card = getIntegrationCard("Microsoft Teams");
  const trigger = await findAction(
    "button",
    "More Microsoft Teams options",
    card,
  );
  return { card, trigger, browser };
}

test("a connected Teams member can grant file access without disconnecting", async () => {
  const { card, trigger, browser } = await setupTeamsFileConsent();
  click(trigger);
  click(await findAction("button", "Update permissions"));
  await waitFor(() => {
    expect(queryAction("button", "Update permissions")).toBeNull();
  });
  expect(browser.calls).toHaveLength(1);
  const href = new URL(browser.calls.at(-1)?.url ?? "", location.href);
  expect(href.pathname).toBe("/api/teams/oauth/connect");
  expect(href.searchParams.get("connectState")).toBe("update-files");
  expect(card).toHaveTextContent("Connected");
});

test("Teams file permissions return focus on Escape and open consent once on Enter", async () => {
  const { trigger, browser } = await setupTeamsFileConsent();
  const user = userEvent.setup({ delay: null });
  trigger.focus();
  await user.keyboard("{Enter}");
  await findAction("button", "Update permissions");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  expect(browser.calls).toHaveLength(0);
  await user.keyboard("{Enter}");
  const update = await findAction("button", "Update permissions");
  update.focus();
  await user.keyboard("{Enter}");
  await waitFor(() => {
    expect(queryAction("button", "Update permissions")).toBeNull();
  });
  expect(browser.calls).toHaveLength(1);
  expect(browser.calls[0]?.url).toContain("connectState=update-files");
});

test("Teams file permission updates are disabled during disconnect", async () => {
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(teamsConnectContract.disconnect, async ({ respond }) => {
    requested.resolve();
    await release.promise;
    return respond(200, { success: true });
  });
  const { card, trigger, browser } = await setupTeamsFileConsent();
  click(trigger);
  const update = await findAction("button", "Update permissions");
  click(await findAction("button", "Disconnect Microsoft Teams"));
  await requested.promise;
  try {
    await waitFor(() => {
      expect(update).toBeDisabled();
    });
    expect(browser.calls).toHaveLength(0);
  } finally {
    mockTeams(context, { isInstalled: true, isAdmin: false, installUrl: null });
    release.resolve();
  }
  await expect(findAction("button", "Connect", card)).resolves.toBeEnabled();
});

test("integrations-teams-009 the independent tenant stays connected while installation starts", async () => {
  mockTeams(context, {
    isInstalled: false,
    isConnected: true,
    tenantName: "Personal identity tenant",
    linkedAccounts: [
      {
        tenantId: "harbor",
        teamsUserId: "user27",
        displayName: null,
        teamsAadObjectId: null,
        userPrincipalName: null,
      },
    ],
    installUrl: "/api/teams/oauth/connect?connectState=admin-install",
  });
  const browser = context.mocks.browser.open();
  await setupIntegrationsPage(context);
  const card = getIntegrationCard("Microsoft Teams");
  expect(card).toHaveTextContent("Connected (Personal identity tenant)");
  click(await findAction("button", "More Microsoft Teams options", card));
  click(await findAction("button", "Install in Teams"));
  const href = new URL(browser.calls.at(-1)?.url ?? "", location.href);
  expect(href.searchParams.get("connectState")).toBe("admin-install");
  expect(card).toHaveTextContent("Connected (Personal identity tenant)");
});

test("Works shows a busy Teams card only before the first status and revalidates on return", async () => {
  const first = createDeferredPromise<void>(context.signal);
  const second = createDeferredPromise<void>(context.signal);
  const returning = createDeferredPromise<void>(context.signal);
  let connected = true;
  context.mocks.api(teamsConnectContract.getStatus, async ({ respond }) => {
    if (connected) {
      await first.promise;
    } else {
      returning.resolve();
      await second.promise;
    }
    return respond(200, {
      isInstalled: true,
      isConnected: connected,
      tenantId: null,
      tenantName: "Harbor",
      isAdmin: true,
      linkedAccounts: [],
      pendingInstallation: false,
      installUrl: null,
      connectUrl: connected ? null : "/api/teams/oauth/connect?flow=connect",
    });
  });
  const page = await startPage({ context, path: "/works" });
  await screen.findByText("Microsoft Teams");
  const card = getIntegrationCard("Microsoft Teams");
  expect(card.querySelector('[aria-busy="true"]')).toBeInTheDocument();
  expect(card.querySelector("button")).toBeNull();
  first.resolve();
  await page.ready;
  await screen.findByText("Connected (Harbor)");
  history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await waitFor(() => {
    expect(card).not.toBeInTheDocument();
  });
  connected = false;
  history.pushState(null, "", "/works");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await returning.promise;
  await screen.findByText("Connected (Harbor)");
  second.resolve();
  await expect(
    screen.findByTestId("teams-connect-button"),
  ).resolves.toBeEnabled();
});

test("Works allows connecting Teams while WeChat status is still loading", async () => {
  mockTeams(context, { isInstalled: true, installUrl: null });
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(integrationsWechatContract.status, async ({ respond }) => {
    requested.resolve();
    await release.promise;
    return respond(200, {
      configured: true,
      status: "disconnected",
      binding: null,
    });
  });

  const page = await startPage({
    context,
    path: "/works",
    featureSwitches: { [FeatureSwitchKey.WechatIntegration]: true },
  });
  await requested.promise;
  await page.content;
  await expect(
    screen.findByTestId("teams-connect-button"),
  ).resolves.toBeEnabled();
  release.resolve();
  await page.ready;
  await expect(
    findAction("button", "Connect", getIntegrationCard("WeChat")),
  ).resolves.toBeEnabled();
});

test("integrations-wechat-005 Escape returns focus to the keyboard connection trigger", async () => {
  const id = crypto.randomUUID();
  context.mocks.api(integrationsWechatContract.status, ({ respond }) => {
    return respond(200, {
      configured: true,
      status: "disconnected",
      binding: null,
    });
  });
  context.mocks.api(integrationsWechatContract.connect, ({ respond }) => {
    return respond(200, {
      id,
      qrContent: "weixin://harbor-consent",
      expiresAt: "2099-04-12T12:00:00.000Z",
    });
  });
  context.mocks.api(integrationsWechatContract.poll, ({ body, respond }) => {
    return body.id === id
      ? respond(200, { status: "verification_required" })
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown attempt" },
        });
  });
  const cancelled = context.mocks.deferred<string>();
  context.mocks.api(integrationsWechatContract.cancel, ({ body, respond }) => {
    cancelled.resolve(body.id);
    return respond(204);
  });
  await setupPage({
    context,
    path: "/works",
    featureSwitches: {
      [FeatureSwitchKey.WechatIntegration]: true,
    },
  });
  const connect = await findAction(
    "button",
    "Connect",
    getIntegrationCard("WeChat"),
  );
  connect.focus();
  const keyboard = userEvent.setup({ delay: null });
  await keyboard.keyboard("{Enter}");
  await expect(
    screen.findByText("Enter the verification code shown in WeChat."),
  ).resolves.toBeInTheDocument();
  expect(screen.getByRole("dialog")).toBeInTheDocument();
  await keyboard.keyboard("{Escape}");
  await expect(cancelled.promise).resolves.toBe(id);
  await waitFor(() => {
    return expect(connect).toHaveFocus();
  });
  expect(screen.queryByRole("dialog")).toBeNull();
});

const wechatScanInstructions =
  "Scan this QR code with WeChat, then confirm on your phone.";
const wechatReturnInstructions =
  "Return to WeChat and send a message to start chatting.";
const wechatReconnectToken = "owner-return-to-wechat";

function openWechatConnectionPage(path: string) {
  return setupPage({
    context,
    path,
    featureSwitches: { [FeatureSwitchKey.WechatIntegration]: true },
    auth: {
      user: {
        id: "wechat-owner",
        fullName: "WeChat Owner",
        email: "owner@example.com",
      },
      organization: {
        activeOrg: { id: "org_wechat", name: "WeChat Workspace" },
        memberships: [{ id: "org_wechat" }],
      },
    },
  });
}

function mockWechatQrService(expiring = false) {
  let active = false;
  const first = "51c72e1b-9756-414e-ba41-f39e09449621";
  const replacement = "416e7c93-5fd7-4acb-b070-0ecd0cbfce93";
  let id = first;
  const expire = context.mocks.deferred<void>();
  context.mocks.api(integrationsWechatContract.status, ({ respond }) => {
    return respond(200, {
      configured: true,
      status: active ? "active" : "disconnected",
      binding: active
        ? {
            workspace: { id: "org_wechat", name: "WeChat Workspace" },
            accountId: "wechat-owner",
          }
        : null,
    });
  });
  context.mocks.api(integrationsWechatContract.connect, ({ respond }) => {
    return respond(200, {
      id,
      qrContent: "https://wechat.test/scan/" + id,
      expiresAt: new Date(now() + 120_000).toISOString(),
    });
  });
  context.mocks.api(
    integrationsWechatContract.poll,
    async ({ body, respond }) => {
      if (body.id !== id) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown QR code" },
        });
      }
      if (expiring && id === first) {
        await expire.promise;
        id = replacement;
        return respond(200, { status: "expired" });
      }
      if (body.verifyCode === "123456") {
        active = true;
        return respond(200, { status: "connected" });
      }
      return respond(200, { status: "verification_required" });
    },
  );
  context.mocks.api(integrationsWechatContract.disconnect, ({ respond }) => {
    active = false;
    return respond(204);
  });
  context.mocks.api(
    integrationsWechatContract.reconnectStatus,
    ({ query, respond }) => {
      return respond(200, { available: query.token === wechatReconnectToken });
    },
  );
  return expire;
}

test("integrations-wechat-002 gets a fresh scannable code after a QR attempt expires", async () => {
  const expiry = mockWechatQrService(true);
  await openWechatConnectionPage("/works");
  click(await findAction("button", "Connect", getIntegrationCard("WeChat")));
  const dialog = within(await screen.findByRole("dialog"));
  expect(dialog.getByText(wechatScanInstructions)).toBeInTheDocument();
  await dialog.findByTestId("wechat-connect-qr");
  expiry.resolve();
  await dialog.findByText("This QR code expired. Create a new one.");
  click(
    await findAction("button", "Connect", await screen.findByRole("dialog")),
  );
  await dialog.findByLabelText("Verification code");
  expect(dialog.getByTestId("wechat-connect-qr")).toBeInTheDocument();
  expect(dialog.queryByText(/QR code expired/u)).toBeNull();
});

test("integrations-wechat-004 verifies a WeChat account and removes its connection from Works", async () => {
  mockWechatQrService();
  await openWechatConnectionPage("/works");
  const card = getIntegrationCard("WeChat");
  click(await findAction("button", "Connect", card));
  const dialog = within(await screen.findByRole("dialog"));
  await fill(await dialog.findByLabelText("Verification code"), "123456");
  click(
    await findAction("button", "Verify", await screen.findByRole("dialog")),
  );
  await within(card).findByText("Connected (WeChat Workspace)");
  expect(screen.queryByRole("dialog")).toBeNull();
  click(await findAction("button", "More options", card));
  click(await findAction("button", "Disconnect"));
  await expect(findAction("button", "Connect", card)).resolves.toBeEnabled();
});

test("integrations-wechat-010 recovers from an unavailable link using a new verified QR code", async () => {
  mockWechatQrService();
  await openWechatConnectionPage("/settings/wechat?token=obsolete");
  await screen.findByText(/This link is unavailable/u);
  expect(queryAction("button", "Reconnect")).toBeNull();
  click(await findAction("link", "Connect with a new QR code"));
  click(await findAction("button", "Connect with a new QR code"));
  await screen.findByTestId("wechat-connect-qr");
  await fill(await screen.findByLabelText("Verification code"), "123456");
  click(await findAction("button", "Verify"));
  await screen.findByText(wechatReturnInstructions);
  expect(location.pathname).toBe("/settings/wechat");
});

test("integrations-wechat-011 an expired reconnect link keeps the original destination for recovery", async () => {
  mockWechatQrService();
  context.mocks.api(
    integrationsWechatContract.reconnect,
    ({ body, respond }) => {
      expect(body.token).toBe(wechatReconnectToken);
      return respond(409, {
        error: { code: "CONFLICT", message: "Link expired" },
      });
    },
  );
  await openWechatConnectionPage(
    "/settings/wechat?token=" + wechatReconnectToken,
  );
  click(await findAction("button", "Reconnect"));
  await screen.findByText(/This link is unavailable/u);
  expect(new URL(location.href).searchParams.get("token")).toBe(
    wechatReconnectToken,
  );
});

test("An owner can confirm the workspace on a reconnect link with the keyboard", async () => {
  let restored = false;
  context.mocks.api(integrationsWechatContract.status, ({ respond }) => {
    return respond(200, {
      configured: true,
      status: restored ? "active" : "disconnected",
      binding: restored
        ? {
            workspace: { id: "org_wechat", name: "WeChat Workspace" },
            accountId: "wechat-owner",
          }
        : null,
    });
  });
  context.mocks.api(
    integrationsWechatContract.reconnectStatus,
    ({ query, respond }) => {
      return respond(200, { available: query.token === wechatReconnectToken });
    },
  );
  const acknowledgment = context.mocks.deferred<void>();
  const submitted = context.mocks.deferred<string>();
  context.mocks.api(
    integrationsWechatContract.reconnect,
    async ({ body, respond }) => {
      submitted.resolve(body.token);
      await acknowledgment.promise;
      restored = true;
      return respond(204);
    },
  );
  await openWechatConnectionPage(
    "/settings/wechat?token=" + wechatReconnectToken,
  );
  const reconnect = await findAction("button", "Reconnect");
  expect(screen.getByText("owner@example.com")).toBeInTheDocument();
  expect(screen.getByText("WeChat Workspace")).toBeInTheDocument();
  expect(screen.queryByTestId("wechat-connect-qr")).toBeNull();
  reconnect.focus();
  await userEvent.keyboard("{Enter}");
  await expect(submitted.promise).resolves.toBe(wechatReconnectToken);
  acknowledgment.resolve();
  await screen.findByText(wechatReturnInstructions);
  expect(location.search).toBe("");
  expect(screen.queryByText("Reconnect", { selector: "button" })).toBeNull();
});
