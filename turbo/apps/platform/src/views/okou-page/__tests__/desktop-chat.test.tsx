import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { mockAuthorization, mockReview } from "./chat-action-fixture.ts";
import {
  readSingleRichClipboardWrite,
  readClipboardItemText,
  parseChatClipboardPayload,
} from "./chat-clipboard-test-helpers.ts";
import {
  openAccountMenu,
  setupAddAccountPage,
} from "./sidebar-account-test-helpers.ts";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { desktop, macComputer } from "./desktop-chat-test-helpers.ts";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import {
  artifactReferencesContract,
  artifactReferencePath,
} from "@okouai/api-contracts/contracts/artifact-references";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  completedConversation,
  selectPassage,
  feedbackItems,
} from "./chat-capability-test-helpers.ts";
import {
  chatThreadMarkReadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatListThread } from "./chat-list-test-helpers.ts";
import {
  mockSidebarThreadStory,
  openThreadMenu,
  threadLinkByTitle,
} from "./sidebar-test-helpers.tsx";
import { membershipPage } from "./project-chat-membership-fixtures.ts";
import {
  ATTACHMENT_THREAD_ID,
  ATTACHMENT_RUN_ID,
  mockMessageArtifactDetails,
  artifactFile,
  mockAttachmentChat,
  findNamedLink,
} from "./chat-attachment-test-helpers.ts";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import type { DesktopComputer } from "../../../lib/desktop-chat.ts";
import { deviceId } from "./remote-device-approval-test-helpers.ts";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within, fireEvent } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  RUN_THREAD_ID,
  RUN_PATH,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  acme,
  design,
  directory,
  invited,
  switchButton,
  switchMenu,
} from "./switcher-directory-fixture.ts";

const context = testContext();

test("the Mac window sends the selected workspace to its verified owner", async () => {
  const bridge = desktop();
  await directory(context, () => {
    return Promise.resolve();
  });
  const menu = await switchMenu();
  expect(bridge.verify).toHaveBeenCalledWith("taylor", acme.id);
  click(await findFastControl("menuitem", design.name, menu));
  expect(bridge.manageAccount.mock.calls).toStrictEqual([
    ["switchWorkspace", design.id],
  ]);
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
  const trigger = await switchButton();
  expect(
    within(trigger).getByRole("img", { name: acme.name }),
  ).toBeInTheDocument();
});

test("the Mac workspace sidebar switches workspaces from the account menu after folding and reopening", async () => {
  const bridge = desktop();
  await directory(
    context,
    () => {
      return Promise.resolve();
    },
    { workspaceMode: true },
  );
  const toggle = await findFastControl("button", "Hide sidebar");
  click(toggle);
  const reveal = await findFastControl("button", "Show sidebar");
  click(reveal);
  const account = await findFastControl("button", "Taylor");
  expect(screen.queryByLabelText("Switch workspace")).toBeNull();
  expect(
    within(account).getByTestId("pending-invitations-badge"),
  ).toBeInTheDocument();
  click(account);
  const workspace = await findFastControl("menuitem", "Switch workspace");
  expect(workspace).toHaveTextContent(acme.name);
  click(workspace);
  await expect(screen.findByText(invited.name)).resolves.toBeInTheDocument();
  expect(screen.getByText("Join")).toBeInTheDocument();
  click(await findFastControl("menuitem", design.name));
  expect(bridge.manageAccount.mock.calls).toStrictEqual([
    ["switchWorkspace", design.id],
  ]);
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
});

test("Sign out from the avatar menu signs out the Mac instead of the embedded session", async () => {
  const bridge = desktop();
  await setupAddAccountPage(context);
  const menu = await openAccountMenu();
  expect(bridge.manageAccount).not.toHaveBeenCalled();
  click(await findFastControl("menuitem", "Sign out", menu));
  expect(bridge.manageAccount.mock.calls).toStrictEqual([["signOut"]]);
  expect(mockedClerk.signOut).not.toHaveBeenCalled();
});

test("connector recovery asks Desktop to manage the account only on a click", async () => {
  const bridge = desktop();
  await setupPage({ context, path: mockReview(context, null) });
  const button = await findButton("Switch account");
  expect(bridge.manageAccount).not.toHaveBeenCalled();
  click(button);
  expect(bridge.manageAccount.mock.calls).toStrictEqual([[]]);
});

test("Desktop returns delegated consent to the signed-in window and checks the requested account", async () => {
  const attemptId = crypto.randomUUID();
  const connectionId = crypto.randomUUID();
  const ticket = "t".repeat(43);
  const authorizationUrl = "https://github.example.test/approval";
  const provider = context.mocks.deferred<string>();
  const open = vi.fn<(id: string, url: string) => Promise<string | null>>(
    () => {
      return provider.promise;
    },
  );
  desktop(undefined, undefined, {
    open,
    cancel: vi.fn<(id: string) => void>(),
  });
  const popup = context.mocks.browser.open(null);
  const target = { kind: "builtin", connectorSlug: "github" } as const;
  const account = { intent: "reconnect", connectionId } as const;
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, {
      results: [],
      pendingAuthorization: {
        connector: "GitHub",
        target,
        authMethod: "oauth",
        family: "builtin",
        account,
        source: "agent",
        scopes: ["read:user"],
      },
    });
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, query, respond }) => {
      expect(params.connectionId).toBe(connectionId);
      expect(query).toStrictEqual(target);
      return respond(
        200,
        connectorAccountFixture(target, {
          id: connectionId,
          displayName: "Work GitHub",
          isDefault: false,
        }),
      );
    },
  );
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, request, respond }) => {
      expect(request.headers.get("X-Okou-Connector-Return")).toBe("desktop");
      expect(body).toMatchObject({
        account,
        completion: { mode: "web", confirmationId: attemptId },
      });
      return respond(200, { authorizationUrl, oauthAttemptId: attemptId });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ request, body, respond }) => {
      expect(request.credentials).toBe("include");
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      return respond(200, { status: "success", username: "tester" });
    },
  );
  context.mocks.api(
    connectorAccountsContract.oauthCompletion,
    ({ query, params, respond }) => {
      expect(params.attemptId).toBe(attemptId);
      expect(query).toStrictEqual(target);
      return respond(200, { connectionId });
    },
  );
  await setupPage({
    context,
    path: mockAuthorization(context, attemptId),
  });
  await screen.findByText("Work GitHub");
  click(await findButton("Reconnect"));
  await waitFor(() => {
    expect(open).toHaveBeenCalledWith(attemptId, authorizationUrl);
  });
  expect(popup.calls).toStrictEqual([]);
  expect(screen.queryByText("GitHub connected")).toBeNull();
  provider.resolve(ticket);
  await screen.findByText("GitHub connected");
});

test("legacy Desktop confirmation keeps its cookie partition and a blocked popup leaves the request usable", async () => {
  desktop();
  const attemptId = crypto.randomUUID();
  const authorizationUrl = "https://github.example.test/approval";
  const external = context.mocks.browser.locationAssign();
  const blocked = context.mocks.browser.open(null);
  let starts = 0;
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, {
      results: [],
      pendingAuthorization: {
        connector: "GitHub",
        target: { kind: "builtin", connectorSlug: "github" },
        authMethod: "oauth",
        family: "builtin",
        account: { intent: "add" },
        source: "agent",
        scopes: ["read:user"],
      },
    });
  });
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ request, respond }) => {
      starts++;
      expect(request.credentials).toBe("include");
      return respond(200, { authorizationUrl, oauthAttemptId: attemptId });
    },
  );
  await setupPage({
    context,
    path: mockAuthorization(context, attemptId),
  });
  click(await findButton("Connect"));
  await screen.findByRole("alert");
  expect(blocked.calls[0]?.url).toBe("about:blank");
  expect(starts).toBe(0);
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  click(await findButton("Reconnect"));
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(external.calls).toStrictEqual([]);
  expect(starts).toBe(1);
  await screen.findByText(/GitHub opens in a new window/u);
});

test.each(["completion", "stop"])(
  "Mac refresh is safe again after sending and run %s",
  async (outcome) => {
    const bridge = desktop();
    const gate = context.mocks.deferred<void>();
    const run = createChatRunFixtures(context).installRunChat({
      sendGate: gate.promise,
    });
    await setupPage({ context, path: RUN_PATH });
    await sendText("Review the launch plan.");
    await expect(bridge.canRefresh()).resolves.toBeFalsy();
    gate.resolve();
    const stop = await findEnabledButton("Stop");
    if (outcome === "stop") {
      click(stop);
      await screen.findByText("Run paused — resume anytime.");
    } else {
      run.completeRun("The plan is ready.");
      await screen.findByText("The plan is ready.");
    }
    await findButton("Send");
    await waitFor(async () => {
      await expect(bridge.canRefresh()).resolves.toBeTruthy();
    });
  },
);

test("Mac refresh is safe after the audio worklet fails to start", async () => {
  const bridge = desktop();
  const opening = context.mocks.deferred<void>();
  const worklet = context.mocks.deferred<void>();
  context.mocks.browser.voiceInput({
    rms: 0.25,
    pcmWorkletReady: () => {
      opening.resolve();
      return worklet.promise;
    },
  });
  await setupPage({ context, path: "/" });
  click(await findEnabledButton("Voice input"));
  await opening.promise;
  await screen.findByText("Opening microphone...");
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  worklet.reject(new Error("Failed to load the recording worklet"));
  await findEnabledButton("Voice input");
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toBeTruthy();
  });
});

test("a pending draft holds the Mac refresh until the server acknowledges it", async () => {
  const bridge = desktop();
  const received = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(composerDraftContract.patch, async ({ respond }) => {
    received.resolve();
    await release.promise;
    return respond(204);
  });
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  await expect(bridge.canRefresh()).resolves.toBeTruthy();
  await fill(editor, "Keep my last edit");
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  await received.promise;
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  release.resolve();
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toBeTruthy();
  });
  expect(editor).toHaveTextContent("Keep my last edit");
});

test("Mac refresh becomes available again after the sent message finishes", async () => {
  const bridge = desktop();
  const run = createChatRunFixtures(context).installRunChat({});
  await setupPage({ context, path: RUN_PATH });
  await findComposerEditor();
  await expect(bridge.canRefresh()).resolves.toBeTruthy();
  await sendText("Check one message");
  await findEnabledButton("Stop");
  await expect(bridge.canRefresh()).resolves.toBeFalsy();

  run.completeRun("Work confirmed.");
  await screen.findByText("Work confirmed.");
  await findButton("Send");
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toBeTruthy();
  });
});

const localId = "b0000000-0000-4000-8000-000000000002";

function computerWindow(initial: Partial<DesktopComputer> = {}) {
  const bridge = macComputer(initial);
  mockDeviceDirectory(context, () => {
    return {
      devices: [localId, deviceId].map((id) => {
        const name = id === localId ? "My laptop" : "Build Mac";
        return {
          id,
          displayName: name,
          ownerAccess: true,
          serviceSessions: true,
          supportsTunnelV3: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id,
              kind: "desktop" as const,
              displayName: name,
              supportsTerminal: true,
              supportsAgent: true,
              supportsRemoteDesktop: true,
              lastSeenAt: null,
            },
          ],
        };
      }),
    };
  });
  return bridge;
}

test("older Mac chat opens local controls in personal settings before registration", async () => {
  const { open, update } = computerWindow();
  context.mocks.data.org({ role: "member" });
  await setupPage({ context, path: "/?settings=preference" });
  await findComposerEditor();
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("button", "This Mac", settings));
  const region = await within(settings).findByRole("region", {
    name: "This Mac",
  });
  expect(open).not.toHaveBeenCalled();
  const card = within(region);
  expect(card.getByText("Local Mac")).toBeInTheDocument();
  expect(card.getByText("Setup needed")).toBeInTheDocument();
  expect(
    queryFastControl("button", "Install…", region),
  ).not.toBeInTheDocument();
  for (const label of ["Set up", "Set up Chrome", "Logs", "Settings"]) {
    click(await findFastControl("button", label, region));
  }
  expect(open.mock.calls).toStrictEqual([
    ["permissions"],
    ["chrome"],
    ["logs"],
    ["settings"],
  ]);
  update({ permissionsReady: true, status: "connecting" });
  await card.findByText("Connecting…");
  expect(
    queryFastControl("button", "Install…", region),
  ).not.toBeInTheDocument();
  update({ permissionsReady: true, status: "online", connectionId: localId });
  click(await findFastControl("button", "Install…", region));
  expect(open).toHaveBeenLastCalledWith("chrome");
  update({ permissionsReady: true, chromeAvailable: false, status: "offline" });
  await card.findByText("Offline");
  expect(card.queryByText("Chrome extension")).not.toBeInTheDocument();
  click(await findFastControl("button", "More options", region));
  click(await findFastControl("menuitem", "Check for updates…"));
  expect(open).toHaveBeenLastCalledWith("updates");
});

function macSettings() {
  return {
    keepAwake: false,
    accessibility: true,
    screenRecording: true,
    accessUpdating: false,
    profiles: [],
  };
}

test("Mac Settings opens General after Personal, and the account menu resumes the same page", async () => {
  const { open, showSettings } = computerWindow({
    settings: macSettings(),
    permissionsReady: true,
    status: "online",
    access: "3h left",
  });
  context.mocks.data.org({ role: "admin" });
  showSettings();
  await setupAddAccountPage(context);
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const view = within(settings);
  const groups = view.getAllByRole("group", {
    name: /^(Personal|App|Workspace)$/u,
  });
  expect(
    groups.map((group) => {
      return group.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Personal", "App", "Workspace"]);
  const app = view.getByRole("group", { name: "App" });
  expect(queryFastControl("button", "Keyboard", app)).toBeInTheDocument();
  await expect(
    findFastControl("button", "General", app),
  ).resolves.toHaveAttribute("aria-current", "page");
  expect(queryFastControl("button", "This Mac", settings)).toBeNull();
  await view.findByText("Local Mac");
  expect(view.queryByText("Account")).not.toBeInTheDocument();
  expect(view.queryByText("Switch workspace")).not.toBeInTheDocument();
  expect(view.queryByText("Sign out")).not.toBeInTheDocument();
  click(view.getByRole("switch", { name: "Keep this Mac awake" }));
  for (const label of ["Open logs", "Check for updates…"]) {
    click(await findFastControl("button", label, settings));
  }
  expect(open.mock.calls).toStrictEqual([["keepAwake"], ["logs"], ["updates"]]);
  click(await findFastControl("button", /Agent access.*3h left/u, settings));
  await view.findByRole("heading", { name: "Computer use" });
  showSettings();
  click(await findFastControl("button", "Agent access", settings));
  expect(open).toHaveBeenLastCalledWith("accessMenu");
  click(await findFastControl("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  const menu = await openAccountMenu();
  click(within(menu).getByText("Settings"));
  const reopened = await screen.findByRole("dialog", { name: "Settings" });
  await within(reopened).findByRole("heading", { name: "Computer use" });
});

test("a legacy This Mac link opens General and walks through the missing permission", async () => {
  const { open, update, applySetting } = computerWindow({
    supportsInWindowSettings: true,
    settings: { ...macSettings(), screenRecording: false },
    chromeAvailable: false,
    canCheckForUpdates: false,
  });
  await setupPage({ context, path: "/?settings=this-mac" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const view = within(settings);
  await view.findByRole("heading", { name: "General" });
  for (const label of ["Chrome extension", "Check for updates…"]) {
    expect(queryFastControl("button", label, settings)).toBeNull();
  }
  click(await findFastControl("button", "Set up computer use", settings));
  const accessibility = await view.findByRole("group", {
    name: "Accessibility",
  });
  expect(within(accessibility).getByText("Enabled")).toBeInTheDocument();
  const recording = view.getByRole("group", { name: "Screen Recording" });
  click(await findFastControl("button", "Enable", recording));
  click(await findFastControl("button", "System Settings", recording));
  expect(queryFastControl("button", "Reconnect", settings)).toBeNull();
  update({ settings: macSettings(), permissionsReady: true });
  click(await findFastControl("button", "Reconnect", settings));
  expect(open.mock.calls).toStrictEqual([
    ["enableScreenRecording"],
    ["recordingSettings"],
  ]);
  expect(applySetting.mock.calls).toStrictEqual([[{ action: "goOnline" }]]);
});

function workProfile() {
  return {
    profileId: localId,
    name: "Work",
    version: "0.3.6",
    active: 0,
    compatible: true,
  };
}

function connectedMac(profiles = [workProfile()]) {
  return macComputer({
    supportsInWindowSettings: true,
    status: "online",
    permissionsReady: true,
    connectionId: localId,
    settings: { ...macSettings(), profiles },
  });
}

test("renaming a Chrome profile stays inline through task activity and supports Escape and Return", async () => {
  const user = userEvent.setup();
  const { applySetting, open, update } = connectedMac();
  await setupPage({ context, path: "/?settings=chrome-extension" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const view = within(settings);
  click(await findFastControl("button", "Rename Work", settings));
  const input = await view.findByRole("textbox", { name: "Rename Work" });
  expect(input).toHaveFocus();
  await fill(input, "Business");
  update({
    settings: { ...macSettings(), profiles: [{ ...workProfile(), active: 1 }] },
  });
  await view.findByText("Active tasks: 1");
  expect(input).toHaveValue("Business");
  await user.keyboard("{Escape}");
  click(await findFastControl("button", "Rename Work", settings));
  const editor = await view.findByRole("textbox", { name: "Rename Work" });
  expect(editor).toHaveValue("Work");
  expect(applySetting).not.toHaveBeenCalled();
  await fill(editor, "    ");
  await expect(
    findFastControl("button", "Save", settings),
  ).resolves.toBeDisabled();
  await fill(editor, "  Off\tice  ");
  await user.keyboard("{Enter}");
  await waitFor(() => {
    expect(applySetting.mock.calls).toStrictEqual([
      [{ action: "saveChromeName", profileId: localId, profileName: "Office" }],
    ]);
  });
  update({
    settings: {
      ...macSettings(),
      profiles: [{ ...workProfile(), name: "Office" }],
    },
  });
  await view.findByText("Office");
  expect(open).not.toHaveBeenCalled();
});

test("a dropped Chrome connection shows recovery, clears the editor and reconnects without setup", async () => {
  const { update, open, applySetting } = connectedMac();
  await setupPage({ context, path: "/?settings=chrome-extension" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("button", "Rename Work", settings));
  const view = within(settings);
  await fill(await view.findByRole("textbox"), "Unsent");
  update({ settings: macSettings() });
  await view.findByText(/Reconnecting… Open the Chrome profile/u);
  expect(queryFastControl("button", "Install…", settings)).toBeNull();
  update({ settings: { ...macSettings(), profiles: [workProfile()] } });
  await view.findByText("Connected");
  expect(view.getByText("Work")).toBeInTheDocument();
  expect(view.queryByRole("textbox")).not.toBeInTheDocument();
  expect(open).not.toHaveBeenCalled();
  expect(applySetting).not.toHaveBeenCalled();
});

test("the Chrome setup guide can reveal the bundled folder and detects a newly connected profile", async () => {
  const { open, update, applySetting } = connectedMac([]);
  await setupPage({ context, path: "/?settings=chrome-extension" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("button", "Set up Chrome", settings));
  const guide = await screen.findByRole("dialog", { name: "Set up Chrome" });
  expect(within(guide).getByText("chrome://extensions")).toBeInTheDocument();
  click(await findFastControl("button", "Show in Finder", guide));
  expect(applySetting.mock.calls).toStrictEqual([[{ action: "revealChrome" }]]);
  update({ settings: { ...macSettings(), profiles: [workProfile()] } });
  await within(guide).findByText("Connected");
  expect(within(guide).getByRole("status")).toHaveTextContent("Work");
  click(await findFastControl("button", "Close", guide));
  click(await findFastControl("button", "Add profile", settings));
  const add = await screen.findByRole("dialog", { name: "Add profile" });
  expect(within(add).getByText("chrome://extensions")).toBeInTheDocument();
  expect(open).not.toHaveBeenCalled();
});

async function decideMacAction(
  container: HTMLElement,
  label: string,
  accept = true,
) {
  click(await findFastControl("button", label, container));
  const prompt = await screen.findByRole("dialog", { name: label });
  click(await findFastControl("button", accept ? label : "Cancel", prompt));
  await waitFor(() => {
    expect(prompt).not.toBeInTheDocument();
  });
}

test("stopping tasks confirms either one Chrome profile or all active profiles inside Settings", async () => {
  const { open, applySetting } = connectedMac([
    { ...workProfile(), active: 1 },
    { ...workProfile(), profileId: deviceId, name: "Other", active: 2 },
  ]);
  await setupPage({ context, path: "/?settings=chrome-extension" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const work = await within(settings).findByRole("group", { name: "Work" });
  await decideMacAction(work, "Stop", false);
  await decideMacAction(settings, "Stop all", false);
  expect(applySetting).not.toHaveBeenCalled();
  await decideMacAction(work, "Stop");
  await decideMacAction(settings, "Stop all");
  expect(applySetting.mock.calls).toStrictEqual([
    [{ action: "stopChromeProfile", profileId: localId }],
    [{ action: "stopAllChrome" }],
  ]);
  expect(open).not.toHaveBeenCalled();
});

test("General retries a failed connection in one click and follows the Mac back online", async () => {
  const { open, applySetting, update } = connectedMac();
  await setupPage({ context, path: "/?settings=app-general" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  const view = within(settings);
  await view.findByText("Online");
  update({ status: "error", busy: true });
  await view.findByText("Connection error");
  await expect(
    findFastControl("button", "Reconnect", settings),
  ).resolves.toBeDisabled();
  expect(applySetting).not.toHaveBeenCalled();
  update({ status: "error", busy: false });
  const reconnect = await findEnabledButton("Reconnect");
  expect(reconnect).toHaveAttribute("data-mac-setting", "goOnline");
  click(reconnect);
  expect(applySetting.mock.calls).toStrictEqual([[{ action: "goOnline" }]]);
  expect(open).not.toHaveBeenCalled();
  update({ status: "connecting" });
  await view.findByText("Connecting…");
  expect(queryFastControl("button", "Reconnect", settings)).toBeNull();
  update({ status: "online" });
  await view.findByText("Online");
  expect(queryFastControl("button", "Reconnect", settings)).toBeNull();
});

test("Computer use offers only workspace durations and targets this Mac's directory record", async () => {
  const { open, applySetting } = macComputer({
    supportsInWindowSettings: true,
    status: "online",
    permissionsReady: true,
    connectionId: localId,
    access: "Ask every time",
    settings: macSettings(),
  });
  const changes: unknown[] = [];
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Studio",
          accessAllowed: false,
          accessExpiresAt: null,
          accessDurations: ["1h", "24h"],
          connections: [
            {
              id: localId,
              displayName: "Studio",
              kind: "desktop",
              lastSeenAt: null,
            },
          ],
          services: [
            {
              service: "exec",
              action: changes.length ? "deny" : "ask",
              expiresAt: null,
            },
          ],
        },
      ],
    };
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, params, respond }) => {
      changes.push({ body, device: params.deviceId });
      return respond(204);
    },
  );
  await setupPage({ context, path: "/?settings=computer-use" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("button", "Agent access", settings));
  const menu = await screen.findByRole("menu");
  expect(within(menu).getByText("Allow for 24 hours")).toBeInTheDocument();
  expect(within(menu).queryByText("Allow always")).not.toBeInTheDocument();
  click(within(menu).getByText("Block access"));
  await within(settings).findByText("Blocked");
  expect(changes).toStrictEqual([
    { device: deviceId, body: { action: "deny", service: "control" } },
  ]);
  expect(open).not.toHaveBeenCalled();
  expect(applySetting).not.toHaveBeenCalled();
});

test("a helper without in-window settings can show Chrome profiles and open setup", async () => {
  const { open, update } = computerWindow({
    settings: macSettings(),
    permissionsReady: true,
  });
  await setupPage({ context, path: "/?settings=chrome-extension" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText(
    "This Mac must be online to connect a Chrome profile.",
  );
  expect(queryFastControl("button", "Reconnect", settings)).toBeNull();
  update({ status: "online" });
  click(await findFastControl("button", "Set up Chrome", settings));
  const profile = {
    profileId: localId,
    name: "Work",
    version: "1.2",
    active: 2,
    compatible: true,
  };
  update({
    status: "online",
    settings: {
      ...macSettings(),
      profiles: [
        profile,
        { ...profile, profileId: deviceId, name: "Personal" },
      ],
    },
  });
  const work = await within(settings).findByRole("group", { name: "Work" });
  expect(queryFastControl("button", "Rename Work", settings)).toBeNull();
  expect(queryFastControl("button", "Stop", work)).toBeNull();
  expect(queryFastControl("button", "Stop all", settings)).toBeNull();
  expect(open.mock.calls).toStrictEqual([["installChrome"]]);
  update({ chromeAvailable: false });
  await within(settings).findByRole("heading", { name: "General" });
});

test("a browser opening a local Mac settings link stays in personal preferences", async () => {
  await setupPage({ context, path: "/?settings=this-mac" });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText("Theme");
  const app = within(settings).getByRole("group", { name: "App" });
  expect(queryFastControl("button", "Keyboard", app)).toBeInTheDocument();
  expect(queryFastControl("button", "General", app)).toBeNull();
  expect(queryFastControl("button", "This Mac", settings)).toBeNull();
});

test("older Mac clients list this Mac but only offer viewers for other devices", async () => {
  const { open, update } = computerWindow();
  await setupPage({ context, path: "/" });
  update({ permissionsReady: true, status: "online", connectionId: localId });
  click(await findFastControl("link", "Devices"));
  await screen.findByRole("heading", { name: "Remote devices" });
  const devices = within(
    await screen.findByRole("tabpanel", { name: /My devices\s*2/ }),
  );
  await devices.findByText("My laptop");
  await devices.findByText("Build Mac");
  click(devices.getByLabelText("Terminal"));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByRole("region", { name: "Terminal" });
  click(devices.getByLabelText("Desktop"));
  await within(panel).findByRole("region", { name: "Desktop" });
  expect(open).not.toHaveBeenCalled();
  update({
    computersAvailable: false,
    chromeAvailable: false,
    connectionId: localId,
  });
  await waitFor(() => {
    expect(devices.queryByLabelText("Terminal")).not.toBeInTheDocument();
    expect(devices.queryByLabelText("Desktop")).not.toBeInTheDocument();
  });
});

function thisMacWindow() {
  return computerWindow({
    connectionId: localId,
    permissionsReady: true,
    status: "online",
    supportsLocalTerminal: true,
  });
}

test("the Mac device details dialog gives way to the requested panel", async () => {
  const { open } = thisMacWindow();
  await setupPage({
    context,
    path: `/computers?scope=remote-control&remoteDevice=${deviceId}`,
  });
  const dialog = await screen.findByRole("dialog");
  click(await findFastControl("link", "Desktop", dialog));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByRole("region", { name: "Desktop" });
  expect(new URLSearchParams(location.search).has("remoteDevice")).toBeFalsy();
  expect(open).not.toHaveBeenCalled();
});

test("this Mac opens its own terminal alongside Agent and blocks its own desktop", async () => {
  const { open } = thisMacWindow();
  await setupPage({
    context,
    path: `/computers?scope=remote-control&pnl_type=node&pnl_connectionId=${localId}`,
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
  });
  const panel = await screen.findByRole("region", { name: "My laptop" });
  click(await findFastControl("button", "Dashboard", panel));
  await findFastControl("menuitem", "Local agents");
  click(await findFastControl("menuitem", "New terminal"));
  await within(panel).findByRole("region", { name: "Terminal" });
  expect(open).not.toHaveBeenCalled();
  click(await findFastControl("button", "Terminal", panel));
  expect(queryFastControl("menuitem", "New desktop")).toBeNull();
  await userEvent.setup().keyboard("{Escape}");
  const before = location.href;
  click(await findFastControl("button", "Open in a new window", panel));
  expect(panel).toBeInTheDocument();
  expect(location.href).toBe(before);
  expect(open).toHaveBeenCalledExactlyOnceWith("terminal", localId);
});

test("a link to this Mac's desktop cannot open a viewer", async () => {
  const { open } = thisMacWindow();
  await setupPage({ context, path: `/computers?desktop=${localId}` });
  await screen.findByText(
    "This configuration is unavailable or you no longer have access.",
  );
  expect(
    queryFastControl("button", "Open Remote Desktop"),
  ).not.toBeInTheDocument();
  expect(open).not.toHaveBeenCalled();
});

test("a link to this Mac's terminal requires a click before opening the native viewer", async () => {
  const { open, update } = thisMacWindow();
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const session = crypto.randomUUID();
  await setupPage({
    context,
    path: `/computers?terminal=${localId}&session=${session}`,
  });
  await screen.findByText(
    "This configuration is unavailable or you no longer have access.",
  );
  expect(queryFastControl("button", "Open Terminal")).toBeNull();
  update({ supportsTerminalSession: true });
  const button = await findFastControl("button", "Open Terminal");
  expect(open).not.toHaveBeenCalled();
  click(button);
  expect(open).toHaveBeenCalledExactlyOnceWith("terminal", localId, session);
  await screen.findByRole("heading", { name: "Remote devices" });
  expect(verifySession).not.toHaveBeenCalled();
});

test("Mac dashboard keeps Agent, Terminal and Desktop in one panel until pop-out", async () => {
  const { open } = thisMacWindow();
  await setupPage({
    context,
    path: `/computers?scope=remote-control&pnl_type=node&pnl_connectionId=${deviceId}`,
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
  });
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  click(await findFastControl("button", "Dashboard", panel));
  await findFastControl("menuitem", "Local agents");
  click(await findFastControl("menuitem", "New terminal"));
  await within(panel).findByRole("region", { name: "Terminal" });
  click(await findFastControl("button", "Terminal", panel));
  click(await findFastControl("menuitem", "New desktop"));
  await within(panel).findByRole("region", { name: "Desktop" });
  expect(new URLSearchParams(location.search).get("pnl_tool")).toBe("desktop");
  expect(open).not.toHaveBeenCalled();
  const before = location.href;
  click(await findFastControl("button", "Open in a new window", panel));
  expect(panel).toBeInTheDocument();
  expect(location.href).toBe(before);
  expect(open).toHaveBeenCalledExactlyOnceWith("desktop", deviceId);
});

test.each([
  ["terminal", "Open Terminal", "Terminal"],
  ["desktop", "Open Remote Desktop", "Desktop"],
])(
  "Mac %s panel links wait for confirmation before connecting inline",
  async (type, label, title) => {
    const { open } = computerWindow();
    context.mocks.api(orgContract.reverification, ({ respond }) => {
      return respond(200, { enabled: true, required: true });
    });
    await setupPage({
      context,
      path: `/computers?scope=remote-control&pnl_type=node&pnl_tool=${type}&pnl_connectionId=${deviceId}`,
    });
    const button = await findFastControl("button", label);
    expect(verifySession).not.toHaveBeenCalled();
    click(button);
    const panel = await screen.findByRole("region", { name: "Build Mac" });
    await within(panel).findByRole("region", { name: title });
    await waitFor(() => {
      expect(verifySession).toHaveBeenCalledWith();
    });
    expect(open).not.toHaveBeenCalled();
  },
);

const answer = "The launch plan is ready.";

async function menuConversation() {
  const show = vi.fn<DesktopMenu>().mockResolvedValue(undefined);
  desktop(undefined, show);
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: completedConversation(answer),
  });
  await setupPage({ context, path: RUN_PATH });
  const reply = await screen.findByText(answer);
  return { reply, show };
}

test("Mac context menu targets the selected passage before the whole reply and preserves the draft", async () => {
  const { reply, show } = await menuConversation();
  const editor = await findComposerEditor();
  await fill(editor, "Keep this outline");
  fireEvent.contextMenu(reply);
  expect(show).toHaveBeenCalledWith(
    ["copyReply", "forkReply", "-", "exportPDF", "shareReply"],
    undefined,
  );
  await selectPassage("launch");
  show.mockResolvedValueOnce({ action: "quote" });
  fireEvent.contextMenu(reply, { clientX: 32, clientY: 30 });
  expect(show).toHaveBeenLastCalledWith([
    "copySelection",
    "-",
    "quote",
    "forkSelection",
    "-",
    "lookup",
  ]);
  await screen.findByRole("textbox", { name: "Ask or comment on this quote" });
  expect(feedbackItems()[0]).toHaveTextContent("launch");
  expect(editor).toHaveTextContent("Keep this outline");
  expect(show).toHaveBeenCalledTimes(2);
});

test("Mac keeps native copy inside selected diff lines and the reply menu outside them", async () => {
  const show = vi.fn<DesktopMenu>().mockResolvedValue(undefined);
  desktop(undefined, show);
  const patch = [
    "~~~diff",
    "diff --git a/notes.txt b/notes.txt",
    "--- a/notes.txt",
    "+++ b/notes.txt",
    "@@ -1 +1 @@",
    "-before",
    "+after",
    "~~~",
  ].join("\n");
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: completedConversation(patch),
  });
  await setupPage({ context, path: RUN_PATH });
  const { root, code } = await waitFor(() => {
    const root = document.querySelector("diffs-container")?.shadowRoot;
    const code = root?.querySelector("pre");
    expect(code).toHaveTextContent("after");
    return { root: root!, code: code! };
  });
  const selection = window.getSelection()!;
  // The document sees the caret at the host. Only the composed range
  // exposes the selected text in the diff's open shadow tree.
  selection.collapse(root.host.parentNode, 0);
  const passage = document.createRange();
  passage.selectNodeContents(code);
  Object.defineProperty(selection, "getComposedRanges", {
    configurable: true,
    value: ({ shadowRoots }: GetComposedRangesOptions) => {
      return shadowRoots?.includes(root) ? [passage] : [];
    },
  });
  const rect = new DOMRect(20, 24, 160, 20);
  vi.spyOn(Range.prototype, "getClientRects").mockReturnValue(
    Object.assign([rect], {
      item: (index: number) => {
        return index === 0 ? rect : null;
      },
    }),
  );
  try {
    const nativeMenu = fireEvent.contextMenu(root.host, {
      clientX: 32,
      clientY: 30,
    });
    expect(nativeMenu).toBeTruthy();
    expect(show).not.toHaveBeenCalled();
    fireEvent.contextMenu(root.host, { clientX: 32, clientY: 64 });
    expect(show).toHaveBeenCalledWith(
      expect.arrayContaining(["copyReply"]),
      undefined,
    );
  } finally {
    Reflect.deleteProperty(selection, "getComposedRanges");
    selection.removeAllRanges();
  }
});

test("Mac reuse appends a sent message without sending or replacing the current draft", async () => {
  const { show } = await menuConversation();
  const editor = await findComposerEditor();
  await fill(editor, "Keep my draft");
  show.mockResolvedValueOnce({ action: "reuse" });
  fireEvent.contextMenu(await screen.findByText("Prepare the first response"));
  expect(show).toHaveBeenCalledWith(["copyMessage", "reuse"], undefined);
  await waitFor(() => {
    expect(editor).toHaveTextContent(
      /Keep my draft\s*Prepare the first response/,
    );
  });
  await expect(findEnabledButton("Send")).resolves.toBeEnabled();
  fireEvent.contextMenu(editor);
  expect(show).toHaveBeenCalledTimes(1);
});

test("Mac right-click and the chat menu button share pin state without disturbing the draft", async () => {
  desktop(undefined, vi.fn<DesktopMenu>());
  const other = chatListThread(14, "Another project");
  mockSidebarThreadStory(context, [other]);
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  await fill(editor, "Keep this outline");

  fireEvent.contextMenu(await screen.findByText("Another project"), {
    button: 2,
    clientX: 48,
    clientY: 122,
  });
  const menu = await screen.findByRole("menu");
  click(await findFastControl("menuitem", "Pin", menu));
  await waitFor(() => {
    expect(threadLinkByTitle("Another project")).toHaveAccessibleName(
      "Another project Pinned",
    );
  });
  openThreadMenu("Another project");
  await expect(findFastControl("menuitem", "Unpin")).resolves.toBeEnabled();
  expect(editor).toHaveTextContent("Keep this outline");
  expect(location.pathname).toBe("/");
});

test("Mac Control-click lets a project chat open beside the current chat", async () => {
  desktop(undefined, vi.fn<DesktopMenu>());
  const { path, member } = await membershipPage(context);
  fireEvent.contextMenu(threadLinkByTitle("Campaign planning"), {
    ctrlKey: true,
  });
  click(await findFastControl("menuitem", "Open in side panel"));
  await screen.findByText("Campaign planning", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname).toBe(path);
  expect(new URLSearchParams(location.search).get("pnl_threadId")).toBe(
    member.id,
  );
});

test("Mac right-click hands the selected chat to the project picker", async () => {
  desktop(undefined, vi.fn<DesktopMenu>());
  const ws = await membershipPage(context);
  fireEvent.contextMenu(threadLinkByTitle("Campaign planning"), { button: 2 });
  click(await findFastControl("menuitem", "Move to Project"));
  const picker = await screen.findByRole("dialog");
  click(await findFastControl("button", "Research", picker));
  await ws.received;
  ws.save.resolve();
  expect(ws.requests).toStrictEqual([
    { chat: ws.member.id, project: ws.research.id },
  ]);
  expect(location.pathname).toBe(ws.path);
});

test("Mac chat menus can mark an unread chat read without opening it", async () => {
  desktop(undefined, vi.fn<DesktopMenu>());
  const other = chatListThread(15, "Release plans");
  mockSidebarThreadStory(context, [other]);
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: { [other.id]: "unread" },
      unreadAt: { [other.id]: other.updatedAt },
    });
  });
  context.mocks.api(chatThreadMarkReadContract.markRead, ({ respond }) => {
    return respond(200, { lastReadAt: other.updatedAt });
  });
  await setupPage({ context, path: "/" });
  const link = await findFastControl("link", /Release plans.*Unread/);
  fireEvent.contextMenu(link, { button: 2 });
  click(await findFastControl("menuitem", "Mark read"));
  await waitFor(() => {
    expect(threadLinkByTitle("Release plans")).toHaveAccessibleName(
      "Release plans",
    );
  });
  openThreadMenu("Release plans");
  await expect(
    findFastControl("menuitem", "Mark unread"),
  ).resolves.toBeEnabled();
  expect(location.pathname).toBe("/");
});

async function setupMacImage(show: DesktopMenu) {
  desktop(undefined, show);
  const fileId = "quay.png";
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: crypto.randomUUID(),
        role: "user",
        content: "Inspect the quay",
        createdAt: "2026-03-10T01:00:00Z",
        fileParts: [
          {
            type: "file",
            filenameSnapshot: fileId,
            fileId,
            contentType: "image/png",
          },
        ],
      },
    ],
  });
  const downloadUrl = "https://media.example.test/original.png";
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(200, {
      url: "https://media.example.test/inline.png",
      downloadUrl,
      expiresAt: "2099-01-01T00:00:00Z",
      publicUrl: null,
    });
  });
  await setupPage({ context, path: "/chats/" + ATTACHMENT_THREAD_ID });
  return { fileId, downloadUrl };
}

test("Mac Preview in Side Panel opens only this image in the panel and keeps Dialog for ordinary clicks", async () => {
  context.mocks.data.userPreferences({ imagePreviewMode: "dialog" });
  await setupMacImage(() => {
    return Promise.resolve({ action: "preview" });
  });
  const image = await findNamedLink("Preview quay.png");
  fireEvent.load(await within(image).findByRole("img", { name: "quay.png" }));
  fireEvent.contextMenu(image);
  const panel = await screen.findByTestId("artifact-sidebar");
  await within(panel).findByRole("group", { name: "quay.png preview" });
  click(image);
  await screen.findByRole("dialog", { name: "quay.png preview" });
  expect(panel).toBeInTheDocument();
});

async function openMacImagePreview(show: DesktopMenu) {
  const { fileId, downloadUrl } = await setupMacImage(show);
  click(await findNamedLink("Preview quay.png"));
  const viewer = await screen.findByTestId("artifact-sidebar");
  return { viewer, fileId, downloadUrl };
}

test("Mac preview saves the authorized original, ignores its margin and never offers sharing for an upload", async () => {
  const deliver = vi.fn<() => Promise<boolean>>().mockResolvedValue(true);
  const show = vi
    .fn<DesktopMenu>()
    .mockResolvedValue({ action: "saveImage", deliver });
  const { viewer, fileId, downloadUrl } = await openMacImagePreview(show);
  fireEvent.contextMenu(
    await within(viewer).findByTestId("zoomable-image-canvas"),
  );
  expect(show).not.toHaveBeenCalled();
  fireEvent.contextMenu(
    await within(viewer).findByTestId("artifact-sidebar-body-image"),
  );
  expect(show).toHaveBeenCalledWith(
    ["copyImage", "saveImage", "openFile", "reveal"],
    expect.objectContaining({ name: fileId }),
  );
  await waitFor(() => {
    expect(deliver).toHaveBeenCalledWith(downloadUrl);
  });
});

test("Mac Copy Image requests fresh pixels and reports a failed image read without replacing the clipboard", async () => {
  context.mocks.browser.requestCacheMode();
  const reads: RequestCache[] = [];
  context.mocks.http.get(
    "https://media.example.test/inline.png",
    ({ request }) => {
      reads.push(request.cache);
      return HttpResponse.error();
    },
  );
  const deliver = vi.fn<() => Promise<boolean>>().mockResolvedValue(true);
  const { viewer } = await openMacImagePreview(() => {
    return Promise.resolve({ action: "copyImage", deliver });
  });
  fireEvent.contextMenu(
    await within(viewer).findByTestId("artifact-sidebar-body-image"),
  );
  await expect(
    screen.findByText("Download failed"),
  ).resolves.toBeInTheDocument();
  expect(reads).toStrictEqual(["reload"]);
  expect(deliver).not.toHaveBeenCalled();
});

test("Mac code menus preserve indentation and do not leak into the reply menu", async () => {
  const code = "function read() {\n  return true;\n}";
  const clipboard = context.mocks.browser.clipboardWriteText();
  const show = vi.fn<DesktopMenu>().mockResolvedValue({ action: "copyCode" });
  desktop(undefined, show);
  const fence = "```";
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: completedConversation(
      [fence + "typescript", code, fence].join("\n"),
    ),
  });
  await setupPage({ context, path: RUN_PATH });
  const body = await waitFor(() => {
    const el = document.querySelector("pre code");
    if (!el) {
      throw new Error("Expected the code block");
    }
    return el;
  });
  fireEvent.contextMenu(body);
  expect(show).toHaveBeenCalledTimes(1);
  expect(show).toHaveBeenCalledWith(["copyCode", "saveCode"], undefined);
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([code + "\n"]);
  });
});

test("Mac file sharing opens the existing private access picker without creating a public link", async () => {
  const show = vi.fn<DesktopMenu>().mockResolvedValue({ action: "shareFile" });
  desktop(undefined, show);
  const fileId = "ba81e000-c558-46d5-a15c-a8fcb50fed25";
  const artifactId = "5fd5e4ad-7030-48f2-a35d-b4cbf65b2d14";
  const path = artifactReferencePath(fileId, "Chart.png");
  mockAttachmentChat(context, {
    chatEvents: [
      {
        role: "assistant",
        content: "Review the [chart](" + path + ").",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "chart-upload",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
  });
  mockMessageArtifactDetails(context, (url) => {
    return [
      artifactFile("Chart.png", {
        url,
        artifactId,
        id: fileId,
        contentType: "image/png",
      }),
    ];
  });
  const original = "https://media.example.test/authorized-chart.png";
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      url: original,
      downloadUrl: original,
      expiresAt: "2099-01-01T00:00:00Z",
      artifactId,
      filename: "Chart.png",
      contentType: "image/png",
      target: { kind: "file", id: fileId },
    });
  });
  context.mocks.api(artifactAccessContract.getVisibility, ({ respond }) => {
    return respond(200, {
      artifactId,
      kind: "file",
      visibility: "private",
      ownerUrl: "https://app.okou.ai" + path,
      shareUrl: null,
      shortUrl: null,
      organization: { id: "org_test", name: "Acme" },
    });
  });
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations: [] });
  });
  const previewChoices: string[] = [];
  context.mocks.data.userPreferences({ imagePreviewMode: "dialog" });
  context.mocks.api(userPreferencesContract.update, ({ body, respond }) => {
    if (body.imagePreviewMode) {
      previewChoices.push(body.imagePreviewMode);
    }
    return respond(200, defaultPreferences());
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.ImagePreviewMode]: true },
  });
  fireEvent.contextMenu(await findNamedLink("chart"));
  expect(show).toHaveBeenCalledWith(
    expect.arrayContaining(["shareFile", "preview", "saveImage"]),
    expect.objectContaining({ key: path, name: path.split("/").at(-1) }),
  );
  await expect(
    screen.findByRole("combobox", { name: "Who can access" }),
  ).resolves.toHaveTextContent("Invited people");
  expect(previewChoices).toStrictEqual([]);
});

test("Mac Copy Message uses the same structured payload as the composer", async () => {
  const { show } = await menuConversation();
  const clipboard = context.mocks.browser.clipboardWrite();
  show.mockResolvedValueOnce({ action: "copyMessage" });
  fireEvent.contextMenu(await screen.findByText("Prepare the first response"));
  const item = await readSingleRichClipboardWrite(clipboard);
  await expect(readClipboardItemText(item, "text/plain")).resolves.toBe(
    "Prepare the first response",
  );
  const payload = parseChatClipboardPayload(
    await readClipboardItemText(item, "text/html"),
  );
  expect(payload.userMessage?.parts).toStrictEqual([
    { type: "text", text: "Prepare the first response" },
  ]);
});

test("Mac Copy Reply writes the complete answer only once", async () => {
  const { reply, show } = await menuConversation();
  const clipboard = context.mocks.browser.clipboardWriteText();
  show.mockResolvedValueOnce({ action: "copyReply" });
  fireEvent.contextMenu(reply);
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([answer]);
  });
});

test("Mac reply sharing asks for an audience before any link is created", async () => {
  const { reply, show } = await menuConversation();
  show.mockResolvedValueOnce({ action: "shareReply" });
  fireEvent.contextMenu(reply);
  const menu = await screen.findByRole("menu");
  expect(within(menu).getByText("Organization")).toBeVisible();
});

test("Mac Fork from Here keeps the original draft behind the fork dialog", async () => {
  const { reply, show } = await menuConversation();
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  show.mockResolvedValueOnce({ action: "forkReply" });
  fireEvent.contextMenu(reply);
  const dialog = await screen.findByRole("dialog");
  await expect(
    within(dialog).findByRole("textbox", { name: "Message" }),
  ).resolves.toBeVisible();
  expect(editor).toHaveTextContent("Keep this draft");
});
