import { createCanvas, loadImage } from "@napi-rs/canvas";
import { integrationsAgentPhoneContract as phoneApi } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsEmailContract } from "@okouai/api-contracts/contracts/integrations-email";
import { integrationsTelegramContract as telegramApi } from "@okouai/api-contracts/contracts/integrations-telegram";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { teamsConnectContract } from "@okouai/api-contracts/contracts/teams-connect";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { DetachedBrowserContext } from "happy-dom";
import jsQR from "jsqr";
import { expect, test, vi } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { triggerAblyEvent } from "../../../mocks/ably.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { externalProtocolHandler } from "../../../test/mocks/external-protocol-handler.ts";
import { createChatLifecycleHelpers } from "./chat-lifecycle-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { macComputer } from "./desktop-chat-test-helpers.ts";
import {
  findAction,
  getAction,
  mockTeams,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import {
  botState,
  chatInstructions,
  openTelegram,
  signedQuery,
  telegramBotUrl,
  telegramPath,
  visitLink,
} from "./telegram-page-fixture.ts";

const context = testContext();

const agentPhoneRequested = "+15555550123";
const agentPhonePrevious = "+15555550456";
const agentPhoneService = "+19039853128";
const agentPhoneCode = {
  code: "12345678",
  expiresAt: "2030-02-01T12:00:00.000Z",
} as const;
const phonePath = "/settings/agentphone";
const whatsAppPath = "/settings/whatsapp";

function signedAgentPhoneQuery(
  channel = "sms",
  { handle = agentPhoneRequested, sig = "42".repeat(32) } = {},
) {
  return (
    "?" +
    new URLSearchParams({
      channel,
      handle,
      agent: "local-device",
      ts: "1795159200",
      sig,
    })
  );
}

function linkedAgentPhone(phoneHandle: string) {
  context.mocks.data.agentPhoneIntegration({
    linked: true,
    phoneHandle,
    agentPhoneNumber: agentPhoneService,
    configured: true,
  });
}

function openAgentPhonePage(path: string) {
  return setupPage({
    context,
    path,
    host: "app.okou.ai",
  });
}

async function followSettings(label: string) {
  click(screen.getByText(label));
  await waitFor(() => {
    expect(location.pathname).toBe("/works");
  });
  await expect(
    screen.findByRole("heading", { name: /Where .+ works/u }),
  ).resolves.toBeInTheDocument();
}

test("agentphone-connect-page-001 A malformed local proof explains why linking cannot start", async () => {
  await openAgentPhonePage(
    phonePath + signedAgentPhoneQuery("sms", { sig: "local-invalid" }),
  );
  await expect(
    screen.findByText("The signature on this link is not valid."),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByText("Connect", { selector: "button" }),
  ).not.toBeInTheDocument();
});

const phonePrompt = "Is this your phone number?";
test.each([
  ["sms", agentPhoneRequested, phonePrompt],
  ["imessage", agentPhoneRequested, phonePrompt],
  ["imessage", "river+chat@example.com", "Is this your account?"],
  ["whatsapp", agentPhoneRequested, phonePrompt],
])(
  "The first %s connection shows %s before a single confirmation",
  async (channel, handle, prompt) => {
    const requests: string[] = [];
    const whatsapp = channel === "whatsapp";
    context.mocks.api(
      whatsapp
        ? integrationsWhatsappContract.getConnectStatus
        : phoneApi.getConnectStatus,
      ({ respond }) => {
        return respond(200, { kind: "connect" });
      },
    );
    context.mocks.api(
      whatsapp
        ? integrationsWhatsappContract.connectWhatsapp
        : phoneApi.connectAgentPhone,
      ({ body, respond }) => {
        requests.push(body.phoneHandle);
        return respond(200, { phoneHandle: body.phoneHandle });
      },
    );
    await openAgentPhonePage(
      (whatsapp ? whatsAppPath : phonePath) +
        signedAgentPhoneQuery(channel, { handle }),
    );
    await screen.findByText(prompt);
    expect(screen.getByText(handle)).toBeVisible();
    expect(requests).toStrictEqual([]);
    click(screen.getByText("Connect", { selector: "button" }));
    await screen.findByRole("heading", {
      name: whatsapp ? "WhatsApp connected" : "Phone number connected",
    });
    expect(requests).toStrictEqual([handle]);
  },
);

test("agentphone-connect-page-003 The signed recipient recognizes the number already linked", async () => {
  linkedAgentPhone(agentPhoneRequested);
  await openAgentPhonePage(phonePath + signedAgentPhoneQuery());
  await expect(
    screen.findByRole("heading", { name: "Phone number connected" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByText("Connect", { selector: "button" }),
  ).not.toBeInTheDocument();
});

test("agentphone-connect-page-004 Keeping the old number returns to Works and switching replaces that number", async () => {
  const replacements: (string | undefined)[] = [];
  linkedAgentPhone(agentPhonePrevious);
  context.mocks.api(phoneApi.connectAgentPhone, ({ body, respond }) => {
    replacements.push(body.replacePhoneHandle);
    return respond(200, { phoneHandle: body.phoneHandle });
  });
  await openAgentPhonePage(phonePath + signedAgentPhoneQuery());
  await screen.findByText("Switch to " + agentPhoneRequested);
  await followSettings("Keep " + agentPhonePrevious);
  expect(replacements).toStrictEqual([]);
  history.back();
  const switchPhone = await screen.findByText(
    "Switch to " + agentPhoneRequested,
  );
  expect(replacements).toStrictEqual([]);
  click(switchPhone);
  await expect(
    screen.findByRole("heading", { name: "Phone number connected" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText(agentPhoneRequested + " is connected.", { exact: false }),
  ).toBeInTheDocument();
  expect(new Set(replacements)).toStrictEqual(new Set([agentPhonePrevious]));
});

test("agentphone-connect-page-006 A rejected switch preserves a working exit for the current number", async () => {
  linkedAgentPhone(agentPhonePrevious);
  const message = "This connection link is invalid or expired.";
  context.mocks.api(phoneApi.connectAgentPhone, ({ respond }) => {
    return respond(400, { error: { code: "BAD_REQUEST", message } });
  });
  await openAgentPhonePage(phonePath + signedAgentPhoneQuery());
  click(await screen.findByText("Switch to " + agentPhoneRequested));
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(message);
  await followSettings("Keep " + agentPhonePrevious);
});

test("agentphone-connect-page-008 The linked overview addresses Messages to the service number and returns to Works", async () => {
  linkedAgentPhone(agentPhoneRequested);
  const messages = externalProtocolHandler("sms:");
  await openAgentPhonePage(phonePath);
  await expect(
    screen.findByText(
      agentPhoneRequested +
        " is connected. Send a text message to start chatting with Okou.",
    ),
  ).resolves.toBeInTheDocument();
  click(screen.getByText("Open Messages"));
  expect(messages).toStrictEqual(["sms:" + agentPhoneService]);
  await followSettings("Back to settings");
});

test("agentphone-connect-page-010 A live phone connection replaces the code dialog with the plain Messages destination", async () => {
  const messages = externalProtocolHandler("sms:");
  context.mocks.data.agentPhoneIntegration({
    linked: false,
    configured: true,
    agentPhoneNumber: agentPhoneService,
  });
  context.mocks.api(phoneApi.createLinkCode, ({ respond }) => {
    return respond(200, agentPhoneCode);
  });
  await openAgentPhonePage(phonePath);
  click(await screen.findByText("Connect", { selector: "button" }));
  const dialog = within(await screen.findByRole("dialog"));
  await dialog.findByText(agentPhoneCode.code);
  const sms = "sms:" + agentPhoneService;
  expect(dialog.getByTestId("agentphone-link-qr")).toHaveAttribute(
    "data-sms-href",
    sms + "?body=" + agentPhoneCode.code,
  );
  const messagesLink = dialog.getByText("Open Messages", { selector: "a" });
  expect(messagesLink).toHaveAttribute("data-mac-app-link");
  click(messagesLink);
  expect(messages).toStrictEqual([sms + "?body=" + agentPhoneCode.code]);
  linkedAgentPhone(agentPhoneRequested);
  context.mocks.ably.trigger("agentphone:changed");
  await expect(
    screen.findByRole("heading", { name: "Phone number connected" }),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  click(screen.getByText("Open Messages"));
  expect(messages).toStrictEqual([sms + "?body=" + agentPhoneCode.code, sms]);
});

test("agentphone-connect-page-013 WhatsApp replaces the verified old number after explicit consent", async () => {
  const old = "+4915123456789";
  const requests: (string | undefined)[] = [];
  context.mocks.api(
    integrationsWhatsappContract.getLinkStatus,
    ({ respond }) => {
      return respond(200, {
        linked: true,
        phoneHandle: old,
        agentPhoneNumber: agentPhoneService,
        configured: true,
      });
    },
  );
  context.mocks.api(
    integrationsWhatsappContract.getConnectStatus,
    ({ respond }) => {
      return respond(200, { kind: "phone_mismatch", currentPhoneHandle: old });
    },
  );
  context.mocks.api(
    integrationsWhatsappContract.connectWhatsapp,
    ({ body, respond }) => {
      requests.push(body.replacePhoneHandle);
      return respond(200, { phoneHandle: body.phoneHandle });
    },
  );
  await openAgentPhonePage(whatsAppPath + signedAgentPhoneQuery("whatsapp"));
  const change = await screen.findByText("Switch to " + agentPhoneRequested);
  expect(requests).toStrictEqual([]);
  click(change);
  await expect(
    screen.findByRole("heading", { name: "WhatsApp connected" }),
  ).resolves.toBeInTheDocument();
  expect(new Set(requests)).toStrictEqual(new Set([old]));
});

test("agentphone-connect-page-015 Keyboard connection opens the verified WhatsApp conversation and restores focus on Escape", async () => {
  context.mocks.api(
    integrationsWhatsappContract.getLinkStatus,
    ({ respond }) => {
      return respond(200, {
        linked: false,
        agentPhoneNumber: agentPhoneService,
        configured: true,
      });
    },
  );
  context.mocks.api(
    integrationsWhatsappContract.createLinkCode,
    ({ respond }) => {
      return respond(200, agentPhoneCode);
    },
  );
  const conversation = "https://wa.me/19039853128";
  context.mocks.http.get(conversation, () => {
    return new Response("<title>Local conversation</title>", {
      headers: { "content-type": "text/html" },
    });
  });
  await openAgentPhonePage(whatsAppPath);
  const connect = await screen.findByText("Connect", { selector: "button" });
  connect.focus();
  expect(connect).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  const dialog = await screen.findByRole("dialog", {
    name: "Connect WhatsApp",
  });
  await within(dialog).findByText(agentPhoneCode.code);
  const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage");
  click(within(dialog).getByText("Open WhatsApp"));
  const tab = tabs.mock.results.at(-1)?.value;
  try {
    await waitFor(() => {
      expect(tab?.url).toBe(conversation + "?text=" + agentPhoneCode.code);
      expect(tab?.mainFrame.document.title).toBe("Local conversation");
    });
  } finally {
    await tab?.close();
  }
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(connect).toHaveFocus();
});

const channelBrowser = createChatLifecycleHelpers(context);

const MAC_BROWSER =
  "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36";
const IPHONE_BROWSER =
  "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1";
const MAC_INSTALLER =
  "http://localhost:3000/api/desktop/updates/stable/darwin/arm64/dmg";

async function openChannels() {
  await setupPage({ context, path: "/works" });
}

function appNames(apps: HTMLElement) {
  return within(apps)
    .getAllByRole("heading", { level: 3 })
    .map((heading) => {
      return heading.textContent;
    })
    .filter((name) => {
      return name !== "Okou apps";
    });
}

test("A Mac user sees the Mac app first and opens the iOS QR code only when they need it", async () => {
  context.mocks.browser.userAgent(MAC_BROWSER);
  await openChannels();
  await screen.findByText(
    "Use the Okou apps or connect through your favorite channels",
  );
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(
    within(apps).getByText("Apple silicon, macOS 14 or later"),
  ).toBeInTheDocument();
  expect(appNames(apps)).toStrictEqual([
    "Okou for Mac",
    "Okou for iOS",
    "Okou for Linux",
  ]);
  const download = await findAction("link", "Download for macOS", apps);
  expect(download).toHaveAttribute("href", MAC_INSTALLER);
  expect(download).toHaveAttribute("target", "_blank");
  expect(screen.getByText("Other channels")).toBeInTheDocument();
  expect(
    screen.queryByRole("img", { name: "TestFlight download QR code" }),
  ).toBeNull();

  click(getAction("button", "Show QR code", apps));
  const dialog = await screen.findByRole("dialog", {
    name: "Get Okou for iOS",
  });
  const qr = within(dialog).getByRole("img", {
    name: "TestFlight download QR code",
  });
  const image = await loadImage(
    Buffer.from(new XMLSerializer().serializeToString(qr)),
  );
  const canvas = createCanvas(384, 384);
  const drawing = canvas.getContext("2d");
  drawing.drawImage(image, 0, 0, 384, 384);
  const pixels = drawing.getImageData(0, 0, 384, 384);
  expect(jsQR(pixels.data, pixels.width, pixels.height)?.data).toBe(
    "https://testflight.apple.com/join/3PE6Vyrz",
  );
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Get Okou for iOS" }),
    ).toBeNull();
  });
  expect(getAction("button", "Show QR code", apps)).toHaveFocus();
});

test("An Intel Mac user sees the compatibility requirement instead of an incompatible installer", async () => {
  channelBrowser.mockMacUserAgentData("x86");
  await openChannels();
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  const requirement = await findAction(
    "button",
    "Requires an Apple silicon Mac",
    apps,
  );
  expect(requirement).toBeDisabled();
  expect(queryAction("link", "Download for macOS", apps)).toBeNull();
  expect(getAction("button", "Show QR code", apps)).toBeEnabled();
});

test("A Linux user sees the Linux app first and copies its install command", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (X11; Linux x86_64)");
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openChannels();
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(appNames(apps)[0]).toBe("Okou for Linux");
  click(getAction("button", "Copy command", apps));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "curl -fsSL https://node.okou.ai | sh",
    ]);
  });
  await expect(
    findAction("button", "Copied", apps),
  ).resolves.toBeInTheDocument();
});

test("An iPhone user opens TestFlight directly and copies the Mac link for later", async () => {
  context.mocks.browser.userAgent(IPHONE_BROWSER);
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openChannels();
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(appNames(apps)[0]).toBe("Okou for iOS");
  expect(getAction("link", "Open TestFlight", apps)).toHaveAttribute(
    "href",
    "https://testflight.apple.com/join/3PE6Vyrz",
  );
  expect(queryAction("button", "Show QR code", apps)).toBeNull();
  expect(queryAction("link", "Download for macOS", apps)).toBeNull();
  click(getAction("button", "Copy Mac download link", apps));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([MAC_INSTALLER]);
  });
});

test("The Mac app manages this Mac instead of offering its own download", async () => {
  macComputer({ status: "online", permissionsReady: true });
  await openChannels();
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(appNames(apps)[0]).toBe("This Mac");
  expect(within(apps).getByText("Online")).toBeInTheDocument();
  expect(queryAction("link", "Download for macOS", apps)).toBeNull();
  click(getAction("button", "Manage", apps));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await expect(
    within(settings).findByText("Local Mac"),
  ).resolves.toBeInTheDocument();
});

const OKOU_ADDRESS = "okou@okou.io";
const LOGIN_EMAIL = "test@example.com";
const LINK_MESSAGE_ID = "e0000000-0000-4000-a000-000000000e01";
const LINK_EXPIRES = 1_900_000_000;
const LINK_SIGNATURE = "a".repeat(64);

interface LinkProof {
  readonly messageId: string;
  readonly expires: number;
  readonly signature: string;
}

interface EmailServer {
  emails: string[];
  codes: string[];
  codeAvailable: boolean;
  /** The latest connection link proof the API received. */
  connected?: LinkProof;
}

/** The member's email integration as the API reports it. */
function mockEmailIntegration(initial: Partial<EmailServer> = {}): EmailServer {
  const server: EmailServer = {
    emails: [],
    codes: ["11112222"],
    codeAvailable: true,
    ...initial,
  };
  context.mocks.api(integrationsEmailContract.getLinkStatus, ({ respond }) => {
    return respond(200, {
      address: OKOU_ADDRESS,
      configured: true,
      emails: [...server.emails],
      availableEmails: [],
      emailSources: {},
    });
  });
  context.mocks.api(integrationsEmailContract.createLinkCode, ({ respond }) => {
    if (!server.codeAvailable) {
      return respond(409, {
        error: { code: "CONFLICT", message: "Code service is busy" },
      });
    }
    const code = server.codes.shift() ?? "99990000";
    return respond(200, { code, expiresAt: "2026-11-20T09:00:00.000Z" });
  });
  context.mocks.api(integrationsEmailContract.connect, ({ body, respond }) => {
    server.connected = body;
    return respond(200, { emailAddress: "verified@example.com" });
  });
  return server;
}

function emailControl(
  role: "button" | "link",
  name: string,
  container: ParentNode = document.body,
): HTMLElement | undefined {
  return queryAllByRoleFast(role, container).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
}

async function findEnabledEmailControl(
  role: "button" | "link",
  name: string,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return await waitFor(() => {
    const found = emailControl(role, name, container);
    expect(found).toBeEnabled();
    return found as HTMLElement;
  });
}

test("connects in the active workspace without asking a multi-workspace user to choose again", async () => {
  const server = mockEmailIntegration();
  const query = new URLSearchParams({
    message: LINK_MESSAGE_ID,
    expires: String(LINK_EXPIRES),
    signature: LINK_SIGNATURE,
  });

  await setupPage({
    context,
    path: `/settings/email?${query.toString()}`,
    auth: {
      user: { id: "email-member", fullName: "Email Member" },
      organization: {
        activeOrg: { id: "org_email_active", name: "Active workspace" },
        memberships: [{ id: "org_email_active" }, { id: "org_email_other" }],
      },
    },
  });

  await expect(
    screen.findByRole("heading", { name: "Email connected" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText(
      "verified@example.com is connected. Your original request will be answered in the same email conversation.",
    ),
  ).toBeInTheDocument();
  // The success notification names the verified sender.
  expect(
    within(document.body).getAllByText("verified@example.com"),
  ).not.toHaveLength(0);
  expect(server.connected).toStrictEqual({
    messageId: LINK_MESSAGE_ID,
    expires: LINK_EXPIRES,
    signature: LINK_SIGNATURE,
  });
  expect(window.location.pathname).toBe("/settings/email");
  expect(emailControl("link", "Open email")).toHaveAttribute(
    "href",
    `mailto:${OKOU_ADDRESS}`,
  );
  // The active workspace is used; no workspace choice is offered.
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(emailControl("button", "Switch workspace")).toBeUndefined();
});

test("opens unsigned email settings with the login email connected", async () => {
  mockEmailIntegration({ emails: [LOGIN_EMAIL] });

  await setupPage({
    context,
    path: "/settings/email",
  });

  const dialog = await screen.findByRole("dialog", {
    name: "Email connections",
  });
  expect(window.location.pathname).toBe("/works");
  await expect(
    within(dialog).findByRole("row", { name: LOGIN_EMAIL }),
  ).resolves.toBeInTheDocument();
  await expect(
    findEnabledEmailControl("button", "Add email", dialog),
  ).resolves.toBeInTheDocument();

  await userEvent.keyboard("{Escape}");

  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  // A direct link has no opener. Escape should leave keyboard navigation on Works.
  expect(document.body).toHaveFocus();
  expect(window.location.pathname).toBe("/works");
  const options = await findEnabledEmailControl("button", "Email options");
  options.focus();
  await userEvent.keyboard("{Enter}");
  await expect(
    findEnabledEmailControl("button", "Manage"),
  ).resolves.toBeVisible();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(options).toHaveFocus();
  });
});

async function openEmailConnections(): Promise<HTMLElement> {
  await setupPage({
    context,
    path: "/works",
  });
  await userEvent.click(
    await findEnabledEmailControl("button", "Email options"),
  );
  await userEvent.click(await findEnabledEmailControl("button", "Manage"));
  return await screen.findByRole("dialog", { name: "Email connections" });
}

test("adds an email from the Works card with a short code and updates the open dialog", async () => {
  const server = mockEmailIntegration({
    emails: [LOGIN_EMAIL],
    codes: ["11112222", "33334444"],
  });
  const dialog = await openEmailConnections();
  click(await findEnabledEmailControl("button", "Add email", dialog));
  await expect(
    within(dialog).findByText("11112222"),
  ).resolves.toBeInTheDocument();
  const user = userEvent.setup({ delay: null });
  const clipboard = context.mocks.browser.clipboardWriteText();

  await user.click(
    await findEnabledEmailControl(
      "button",
      "Copy connection code 11112222",
      dialog,
    ),
  );
  await waitFor(() => {
    expect(clipboard.writes.at(-1)).toBe("11112222");
  });
  click(await findEnabledEmailControl("button", "Generate new code", dialog));

  await expect(
    within(dialog).findByText("33334444"),
  ).resolves.toBeInTheDocument();
  const emailLink = emailControl("link", "Open email", dialog);
  expect(emailLink).toHaveAttribute("data-mac-app-link");
  expect(emailLink).toHaveAttribute(
    "href",
    `mailto:${OKOU_ADDRESS}?subject=33334444&body=33334444`,
  );

  // The member sends the code, and the API announces the new sender.
  server.emails = [LOGIN_EMAIL, "new.sender@example.com"];
  context.mocks.ably.trigger("email:changed");

  await expect(
    within(dialog).findByRole("row", { name: "new.sender@example.com" }),
  ).resolves.toBeInTheDocument();
  expect(window.location.pathname).toBe("/works");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  expect(document.activeElement).toBe(emailControl("button", "Email options"));
});

test("keeps a failed code request in the dialog and lets the user retry", async () => {
  const server = mockEmailIntegration({
    emails: [LOGIN_EMAIL],
    codes: ["12345678"],
    codeAvailable: false,
  });
  const dialog = await openEmailConnections();

  click(await findEnabledEmailControl("button", "Add email", dialog));

  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Could not create a connection code. Try again.",
  );
  expect(screen.getByRole("dialog", { name: "Email connections" })).toBe(
    dialog,
  );

  server.codeAvailable = true;
  click(await findEnabledEmailControl("button", "Add email", dialog));

  await expect(
    within(dialog).findByText("12345678"),
  ).resolves.toBeInTheDocument();
  expect(within(dialog).queryByRole("alert")).not.toBeInTheDocument();
});

const teamsAccount = Object.freeze({
  tenantId: "harbor-tenant",
  teamsUserId: "harbor-member",
  teamsAadObjectId: null,
  displayName: "Elian",
  userPrincipalName: "elian@example.test",
});
const teamsSettingsPath = "/settings/teams";

test("teams-connect-page-001 a bare return displays the verified Teams connection without opening a tab", async () => {
  mockTeams(context, {
    isConnected: true,
    linkedAccounts: [teamsAccount],
    connectUrl: null,
  });
  const browser = context.mocks.browser.open();
  await setupPage({
    context,
    path: teamsSettingsPath + "?teamName=False+team&botName=False+bot",
  });
  await screen.findByText("Connected to Microsoft Teams");
  expect(
    screen.getByText("Your Teams account is connected."),
  ).toBeInTheDocument();
  const link = await findAction("link", "Open Teams");
  expect(link).toHaveAttribute("href", "https://teams.microsoft.com/");
  expect(link).toHaveAttribute("target", "_blank");
  expect(browser.calls).toStrictEqual([]);
  expect(screen.queryByText(/False team|False bot/u)).toBeNull();
  expect(screen.queryByText("Update permissions")).toBeNull();
});

test("a linked Teams account can explicitly authorize file access from its connection page", async () => {
  const browser = context.mocks.browser.open();
  const connectUrl = "https://teams.example.test/authorize?connectState=linked";
  mockTeams(context, {
    isConnected: true,
    linkedAccounts: [teamsAccount],
    connectUrl,
  });
  await setupPage({ context, path: teamsSettingsPath });
  const update = await findAction("button", "Update permissions");
  expect(browser.calls).toStrictEqual([]);
  click(update);
  const opened = new URL(browser.calls.at(-1)?.url ?? "");
  expect(opened.origin + opened.pathname).toBe(
    "https://teams.example.test/authorize",
  );
  expect(opened.searchParams.get("connectState")).toBe("linked");
});

test("teams-connect-page-005 the caller cannot use a different member's connected identity", async () => {
  mockTeams(context, {
    isConnected: true,
    linkedAccounts: [teamsAccount],
    tenantId: teamsAccount.tenantId,
    connectUrl: "https://teams.example.test/authorize?connectState=linked",
  });
  await setupPage({
    context,
    path:
      teamsSettingsPath + "?tenantId=harbor-tenant&teamsUserId=another-member",
  });
  await screen.findByText("Connect Microsoft Teams");
  expect(screen.queryByText("Update permissions")).toBeNull();
  expect(
    screen.getByText(
      "The requested Teams account or workspace does not match the current connection.",
    ),
  ).toBeInTheDocument();
});

test("teams-connect-page-008 a blocked authorization keeps the draft and leaves the retry enabled", async () => {
  const browser = context.mocks.browser.open(null);
  mockTeams(context, { connectUrl: "https://teams.example.test/authorize" });
  await setupPage({
    context,
    path: teamsSettingsPath + "?prompt=Keep+my+draft",
  });
  const authorize = await findAction("button", "Authorize Microsoft Teams");
  click(authorize);
  const url = new URL(browser.calls.at(-1)?.url ?? "");
  expect(url.origin + url.pathname).toBe(
    "https://teams.example.test/authorize",
  );
  expect(url.searchParams.get("prompt")).toBe("Keep my draft");
  expect(authorize).toBeEnabled();
  expect(screen.getByText("Connect Microsoft Teams")).toBeInTheDocument();
});

test("teams-connect-page-009 a visibility return reconciles the pending installation", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const browser = context.mocks.browser.open();
  mockTeams(context, {
    pendingInstallation: true,
    linkedAccounts: [teamsAccount],
    installUrl: "https://teams.microsoft.com/l/app/install-harbor",
  });
  await setupPage({ context, path: teamsSettingsPath });
  await screen.findByText("Install in Teams to finish");
  expect(browser.calls).toStrictEqual([]);
  visibility.changeTo("hidden");
  mockTeams(context, {
    isConnected: true,
    isInstalled: true,
    linkedAccounts: [teamsAccount],
  });
  visibility.changeTo("visible");
  await screen.findByText("Connected to Microsoft Teams");
  expect(location.pathname).toBe(teamsSettingsPath);
});

test("teams-connect-page-010 an installation notification after attachment reaches the Teams launch page", async () => {
  const subscription = context.mocks.ably.deferSubscribeOnChannel(
    "user-org:test-user-123:org_default:member",
    "teams:changed",
  );
  mockTeams(context, { pendingInstallation: true });
  await startPage({
    context,
    path: teamsSettingsPath,
  });
  await subscription.started;
  await screen.findByText("Install in Teams to finish");
  mockTeams(context, {
    isInstalled: true,
    isConnected: true,
    linkedAccounts: [teamsAccount],
  });
  subscription.attach();
  context.mocks.ably.trigger("teams:changed", {});
  await screen.findByText("Connected to Microsoft Teams");
  const launch = await findAction("link", "Open Teams");
  expect(launch).toHaveAttribute("href", "https://teams.microsoft.com/");
  expect(launch).toHaveAttribute("target", "_blank");
});

test("teams-connect-page-011 a scoped reinstall and the Teams home link retain their different destinations", async () => {
  const installation = "https://teams.microsoft.com/l/app/contract-upgrade";
  mockTeams(context, {
    isInstalled: true,
    isConnected: true,
    linkedAccounts: [teamsAccount],
    permissionMismatch: true,
    reinstallUrl: installation,
  });
  const params = new URLSearchParams({
    tenantId: teamsAccount.tenantId,
    teamsUserId: teamsAccount.teamsUserId,
    serviceUrl: "https://elsewhere.example.test/bot",
  });
  await setupPage({
    context,
    path: teamsSettingsPath + "?" + params.toString(),
  });
  await screen.findByText("Connected to Microsoft Teams");
  await expect(
    findAction("link", "Reinstall in Teams"),
  ).resolves.toHaveAttribute("href", installation);
  await expect(findAction("link", "Open Teams")).resolves.toHaveAttribute(
    "href",
    "https://teams.microsoft.com/",
  );
});

test("teams-connect-page-012 returning to Works during refresh discards the late Teams status", async () => {
  mockTeams(context);
  const visibility = context.mocks.browser.visibilityState("visible");
  await setupPage({ context, path: teamsSettingsPath });
  const back = await findAction("link", "Back to settings");
  const pending = createDeferredPromise<AbortSignal>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  const replied = createDeferredPromise<void>(context.signal);
  context.mocks.api(
    teamsConnectContract.getStatus,
    async ({ request, respond }) => {
      if (!pending.settled()) {
        pending.resolve(request.signal);
        await release.promise;
        replied.resolve();
      }
      return respond(200, {
        isInstalled: true,
        pendingInstallation: false,
        isConnected: true,
        isAdmin: true,
        tenantId: teamsAccount.tenantId,
        tenantName: null,
        installUrl: null,
        connectUrl: null,
        linkedAccounts: [teamsAccount],
      });
    },
  );
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  const signal = await pending.promise;
  click(back);
  await screen.findByText("Discord");
  expect(window.location.pathname).toBe("/works");
  release.resolve();
  await replied.promise;
  expect(signal.aborted).toBeTruthy();
  expect(screen.getByText("Discord")).toBeInTheDocument();
  expect(screen.queryByText("Connected to Microsoft Teams")).toBeNull();
});

test("teams-connect-page-013 signing in preserves the full incoming Teams conversation", async () => {
  const fields = new URLSearchParams({
    orgId: "org_guest",
    tenantId: "west",
    teamsUserId: "kelly",
    teamsAadObjectId: "aad-kelly",
    teamId: "support",
    conversationId: "case/44",
    activityId: "reply 6",
    channelId: "escalations",
    threadId: "thread:alpha",
    serviceUrl: "https://gateway.example.test/conversation",
    error: "account missing",
  });
  const path = teamsSettingsPath + "?" + fields.toString();
  const incoming = createTestRuntime(context);
  await startPage({ context: incoming, path, auth: null });
  await waitFor(() => {
    return expect(window.location.pathname).toBe("/sign-in");
  });
  const destination = new URL(window.location.href);
  const returnTo = new URL(destination.searchParams.get("redirect_url") ?? "");
  expect(returnTo.pathname + returnTo.search).toBe(path);
  await startPage({
    context,
    host: destination.host,
    path: destination.pathname + destination.search,
    auth: null,
  });
  const form = await screen.findByTestId("clerk-sign-in");
  const target = new URL(
    form.dataset.clerkForceRedirectUrl ?? "",
    window.location.origin,
  );
  expect(target.pathname).toBe(teamsSettingsPath);
  expect(target.origin + target.pathname + target.search).toBe(returnTo.href);
});

test("teams-connect-page-017 a linked member can open Teams without a bot installation in the named workspace", async () => {
  mockTeams(context, {
    isConnected: true,
    isInstalled: false,
    tenantId: teamsAccount.tenantId,
    linkedAccounts: [teamsAccount],
  });
  await setupPage({
    context,
    path:
      teamsSettingsPath +
      "?orgId=org_external&tenantId=" +
      teamsAccount.tenantId +
      "&teamsUserId=" +
      teamsAccount.teamsUserId,
  });
  await screen.findByText("Your Teams account is connected.");
  expect(screen.getByText("Connected to Microsoft Teams")).toBeInTheDocument();
});

test("telegram-settings-002 A status marker leaves an unlinked official bot ready to authorize", async () => {
  botState(context);
  await openTelegram(context, telegramPath + "?status=connected");
  await expect(
    screen.findByText("Continue with Telegram"),
  ).resolves.toBeEnabled();
  expect(screen.queryByText(chatInstructions)).toBeNull();
  expect(location.pathname).toBe(telegramPath);
});

test("telegram-settings-004 Reloading an already linked bot leaves the bot tab closed until Open Telegram", async () => {
  botState(context, "99001");
  const writes = vi.fn<() => void>();
  context.mocks.api(telegramApi.link, ({ respond }) => {
    writes();
    return respond(400, {
      error: { code: "BAD_REQUEST", message: "Unexpected link" },
    });
  });
  const opened = vi.spyOn(window, "open");
  const path = telegramPath + "?status=connected";
  await openTelegram(context, path);
  await screen.findByText(chatInstructions);
  cleanup();
  await openTelegram(createTestRuntime(context), path);
  await expect(
    screen.findByText(chatInstructions),
  ).resolves.toBeInTheDocument();
  expect(opened).not.toHaveBeenCalled();
  expect(writes).not.toHaveBeenCalled();
  await visitLink(context, "Open Telegram", telegramBotUrl);
});

test("telegram-settings-005 A different linked identity shows both accounts and offers workspace management", async () => {
  botState(context, "99002");
  await openTelegram(context, telegramPath + signedQuery);
  await expect(
    screen.findByText("A different Telegram account is connected"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText(/@actual_name.*99001/)).toBeInTheDocument();
  expect(screen.queryByText("Connect")).toBeNull();
  expect(location.search).toContain("sig=" + "71".repeat(32));
  await visitLink(
    context,
    "Manage connected account",
    "https://app.okou.ai/works",
  );
});

test.each([
  ["tgUserName=river&tgDisplayName=River+Li", "@river"],
  ["tgDisplayName=River+Li", "River Li"],
])(
  "Telegram identifies the requested account as %s before connecting",
  async (query, label) => {
    botState(context);
    await openTelegram(
      context,
      telegramPath + signedQuery.replace("?", "?" + query + "&"),
    );
    await screen.findByText("Is this your account?");
    expect(screen.getByText(label)).toBeVisible();
    expect(screen.getByText("99001")).toBeVisible();
    expect(screen.getByText("Connect", { selector: "button" })).toBeEnabled();
  },
);

test("telegram-settings-006 The signed link survives a pending save and is consumed only after successful binding", async () => {
  botState(context);
  const gate = createDeferredPromise<void>(context.signal),
    received = createDeferredPromise<void>(context.signal);
  const requests: string[] = [];
  context.mocks.api(telegramApi.link, async ({ body, respond }) => {
    const id = body.connectSignature?.telegramUserId ?? "";
    requests.push(id);
    received.resolve();
    await gate.promise;
    botState(context, id);
    return respond(200, { telegramUserId: id, botUsername: "support_bot" });
  });
  await openTelegram(context, telegramPath + signedQuery);
  await screen.findByText("99001");
  expect(requests).toStrictEqual([]);
  click(await screen.findByText("Connect"));
  await received.promise;
  expect(location.search).toContain("sig=");
  expect(screen.queryByText(chatInstructions)).toBeNull();
  expect(screen.queryByText("Connected to Telegram!")).toBeNull();
  gate.resolve();
  await expect(
    screen.findByText(chatInstructions),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(new URL(location.href).searchParams.has("sig")).toBeFalsy();
  });
  const url = new URL(location.href);
  expect(url.searchParams.has("tgUser")).toBeFalsy();
  expect(url.searchParams.getAll("context")).toStrictEqual(["phone", "inbox"]);
  expect(url.hash).toBe("#message");
  expect(requests).toStrictEqual(["99001"]);
});

test("telegram-settings-007 A refused signed link retains retry and the bot destination", async () => {
  botState(context);
  context.mocks.api(telegramApi.link, ({ respond }) => {
    return respond(400, {
      error: {
        code: "BAD_REQUEST",
        message: "Invalid or expired connect link.",
      },
    });
  });
  await openTelegram(context, telegramPath + signedQuery);
  click(await screen.findByText("Connect"));
  await waitFor(() => {
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Invalid or expired connect link.",
    );
  });
  expect(screen.getByText("Connect")).toBeEnabled();
  expect(location.search).toContain("sig=");
  await visitLink(context, "Open Telegram", telegramBotUrl);
});

test.each([
  ["009", "focus"],
  ["010", "visibilitychange"],
] as const)(
  "telegram-settings-%s Standalone %s reloads verified Telegram membership",
  async (_id, event) => {
    botState(context);
    context.mocks.browser.standaloneDisplayMode(true);
    const writes = vi.fn<() => void>();
    context.mocks.api(telegramApi.link, ({ respond }) => {
      writes();
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Unexpected link" },
      });
    });
    const subscription = context.mocks.ably.deferSubscribeOnChannel(
      "user-org:test-user-123:org_default:member",
      "telegram:changed",
    );
    await openTelegram(context, telegramPath);
    await screen.findByText("Continue with Telegram");
    await subscription.started;
    botState(context, "99001");
    (event === "focus" ? window : document).dispatchEvent(new Event(event));
    await expect(
      screen.findByText(chatInstructions),
    ).resolves.toBeInTheDocument();
    expect(writes).not.toHaveBeenCalled();
    subscription.attach();
  },
);

test("telegram-settings-013 An unsupported bot has no connection action", async () => {
  await openTelegram(context, telegramPath + "?bot=unknown");
  await expect(
    screen.findByText("Connect link is incomplete"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Connect")).toBeNull();
});

async function setupWhatsappPairing() {
  let paired = false;
  const agentPhoneNumber = "+12025550199";
  context.mocks.api(
    integrationsWhatsappContract.getLinkStatus,
    ({ respond }) => {
      return paired
        ? respond(200, {
            configured: true,
            agentPhoneNumber,
            linked: true,
            phoneHandle: "+4915123456789",
          })
        : respond(200, { configured: true, agentPhoneNumber, linked: false });
    },
  );
  context.mocks.api(
    integrationsWhatsappContract.createLinkCode,
    ({ respond }) => {
      return respond(200, {
        code: "12345678",
        expiresAt: "2027-01-10T09:10:00Z",
      });
    },
  );
  context.mocks.api(integrationsWhatsappContract.unlink, ({ respond }) => {
    paired = false;
    return respond(204);
  });
  await setupPage({
    context,
    path: "/works",
  });
  const button = await findFastControl("button", "Connect WhatsApp");
  await waitFor(() => {
    return expect(button).toBeEnabled();
  });
  return {
    button,
    link() {
      paired = true;
      triggerAblyEvent("agentphone:changed");
    },
  };
}

test("whatsapp-001 Pairing instructions lead to the verified account and disconnect restores the connect action", async () => {
  const w = await setupWhatsappPairing();
  click(w.button);
  const dialog = await screen.findByRole("dialog");
  const view = within(dialog);
  await view.findByText("12345678");
  const destination = "https://wa.me/12025550199?text=12345678";
  expect(view.getByText("Open WhatsApp").closest("a")).toHaveAttribute(
    "href",
    destination,
  );
  expect(view.getByLabelText("Scan to connect WhatsApp")).toHaveAttribute(
    "data-whatsapp-href",
    destination,
  );
  expect(view.getByText(/Meta's policies/)).toBeInTheDocument();
  w.link();
  await screen.findByText(/Connected.*4915123456789/);
  expect(dialog).not.toBeInTheDocument();
  click(await findFastControl("button", "WhatsApp options"));
  click(await screen.findByText("Disconnect", { exact: true }));
  await expect(
    findFastControl("button", "Connect WhatsApp"),
  ).resolves.toBeEnabled();
});

test("whatsapp-003 Escape returns keyboard focus from the link code to Connect WhatsApp", async () => {
  const { button } = await setupWhatsappPairing();
  const user = userEvent.setup({ delay: null });
  button.focus();
  expect(button).toHaveFocus();
  await user.keyboard("{Enter}");
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("12345678");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(button).toHaveFocus();
});
