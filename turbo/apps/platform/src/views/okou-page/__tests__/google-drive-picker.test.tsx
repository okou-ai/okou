import {
  chatConnectorAccessContract,
  type MemberConnectorOverviewEntry,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { googleDriveCatalogItem } from "./chat-navigation-artifact-test-helpers.ts";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { beforeEach, expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { installGoogleSdk } from "./google-drive-picker-test-helpers.ts";

const context = testContext();
beforeEach(() => {
  mockGoogleDriveIdentity({ "picker-account-b": "outside@example.test" });
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    ({ respond }) => {
      return respond(200, []);
    },
  );
});
const config = Object.freeze({
  clientId: "demo-client",
  appId: "123456789",
  developerKey: "demo-browser-key",
});
const selectedDriveUrl =
  "https://www.googleapis.com/drive/v3/files/selected-file";
const selectedBytes = "PDF contents from Drive";
const accountB = "picker-account-b";
const selectedFile = Object.freeze({
  id: "30000000-0000-4000-8000-000000000821",
  filename: "Planning brief",
  contentType: "application/pdf",
  size: selectedBytes.length,
  url: "/artifacts/30000000000040008000000000000821.pdf",
});

function configurePicker() {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
}

async function openAddMenu() {
  click(await findFastControl("button", "Add"));
  return await screen.findByRole("menu", { name: "Add" });
}

async function clickUploadFromDrive() {
  const menu = await openAddMenu();
  const item = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  await waitFor(() => {
    expect(item).not.toHaveAttribute("aria-disabled", "true");
  });
  click(item);
}

const findGooglePicker = () => {
  return screen.findByRole("dialog", { name: "Google file picker" });
};

async function chooseGoogleAccount() {
  const menu = await findDriveMenu();
  click(await findFastControl("menuitem", "Choose a Google account", menu));
}

async function chooseAnotherGoogleAccount() {
  const menu = await findDriveMenu();
  click(await findFastControl("menuitem", "Use another Google account", menu));
}

function findDriveMenu() {
  return screen.findByRole("menu", {
    name: /^(Switch account|Upload from Google Drive)$/u,
  });
}

async function launchPicker() {
  await clickUploadFromDrive();
  await chooseGoogleAccount();
  return await findGooglePicker();
}

test("pasted Drive and Docs URLs use standard link styling", async () => {
  const sdk = installGoogleSdk(context);
  await setupPage({
    context,
    path: "/",
  });
  const editor = await findComposerEditor();
  const docsUrl = "https://docs.google.com/document/d/example/edit?usp=sharing";
  const driveUrl = "https://drive.google.com/file/d/example/view";
  const user = userEvent.setup();
  await user.click(editor);
  await user.paste(`${docsUrl}\n${driveUrl}`);
  await expect(screen.findByText(docsUrl)).resolves.toHaveClass("text-link");
  await expect(screen.findByText(driveUrl)).resolves.toHaveClass("text-link");
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("reopening Add recovers from missing Picker configuration and reuses a successful response", async () => {
  const sdk = installGoogleSdk(context);
  let available = false;
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    if (available) {
      return respond(200, config);
    }
    return respond(503, {
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
  });
  await setupPage({ context, path: "/" });
  await clickUploadFromDrive();
  await chooseGoogleAccount();
  await expect(
    screen.findByText(/^Couldn't open Google Drive/),
  ).resolves.toBeInTheDocument();
  expect(sdk.initTokenClient).not.toHaveBeenCalled();

  available = true;
  await launchPicker();
  await cancelGooglePicker();
  available = false;
  await clickUploadFromDrive();
  await cancelGooglePicker();
});

test.each([
  ["Picker script", 2, 3],
  ["Identity script", 2, 3],
  ["module download", 3, 4],
  ["incomplete module", 2, 2],
] as const)(
  "reopening Add recovers from a failed Google SDK load (%s) without downloading successful scripts again",
  async (failure, firstRequests, totalRequests) => {
    const sdk = installGoogleSdk(context, { loaded: false });
    configurePicker();
    await setupPage({ context, path: "/" });
    await clickUploadFromDrive();
    await act(() => {
      sdk.finishScripts(failure);
    });
    await chooseGoogleAccount();
    await expect(
      screen.findByText(/^Couldn't open Google Drive/),
    ).resolves.toBeInTheDocument();
    expect(sdk.initTokenClient).not.toHaveBeenCalled();
    expect(sdk.scriptRequests).toHaveLength(firstRequests);

    await clickUploadFromDrive();
    await act(() => {
      sdk.finishScripts();
    });
    await chooseGoogleAccount();
    await cancelGooglePicker();
    await clickUploadFromDrive();
    await cancelGooglePicker();
    expect(sdk.scriptRequests).toHaveLength(totalRequests);
  },
);

test("after preparation, keyboard selection opens Drive and cancel returns focus to Add", async () => {
  installGoogleSdk(context);
  const configuration = context.mocks.deferred<typeof config>();
  context.mocks.api(
    googleDrivePickerContract.getConfig,
    async ({ respond }) => {
      return respond(200, await configuration.promise);
    },
  );
  await setupPage({ context, path: "/" });
  const add = await findFastControl("button", "Add");
  const user = userEvent.setup();
  await user.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  const item = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  expect(item).not.toHaveAttribute("aria-disabled", "true");

  await user.keyboard("{Home}{ArrowDown}");
  expect(item).toHaveFocus();
  await user.keyboard("{Enter}");
  const submenu = await findDriveMenu();
  expect(menu).toBeVisible();
  expect(submenu).toBeVisible();
  expect(menu).toContainElement(item);
  const other = await findFastControl(
    "menuitem",
    "Choose a Google account",
    submenu,
  );
  await waitFor(() => {
    expect(other).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  await act(() => {
    configuration.resolve(config);
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Cancel", picker));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
});

const personalDrive = Object.freeze({
  connectionId: "a0000000-0000-4000-a000-000000000822",
  authMethod: "oauth",
  displayName: null,
  externalId: "personal-id",
  externalEmail: "personal@example.test",
  externalUsername: null,
  enabled: true,
});

const workDrive = Object.freeze({
  ...personalDrive,
  connectionId: "a0000000-0000-4000-a000-000000000823",
  externalId: "work-id",
  externalEmail: "work@example.test",
});

function mockDriveAccounts(
  accounts: () => MemberConnectorOverviewEntry["accounts"],
) {
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    ({ query, respond }) => {
      expect(query).toStrictEqual({
        kind: "builtin",
        connectorSlug: "google-drive",
      });
      return respond(200, [
        {
          target: { kind: "builtin", connectorSlug: "google-drive" },
          label: "Google Drive",
          icon: null,
          hasPermissions: false,
          accounts: accounts(),
        },
      ]);
    },
  );
}

function mockGoogleDriveIdentity(
  accountsByToken: Readonly<Record<string, string>>,
) {
  context.mocks.http.get(
    "https://www.googleapis.com/drive/v3/about",
    ({ request }) => {
      const token = request.headers
        .get("Authorization")
        ?.replace(/^Bearer /u, "");
      const emailAddress = token && accountsByToken[token];
      return emailAddress
        ? HttpResponse.json({ user: { emailAddress } })
        : new HttpResponse(null, { status: 401 });
    },
  );
}

async function findDriveAccount(email: string) {
  const menu = await findDriveMenu();
  return await waitFor(() => {
    const account = queryAllByRoleFast("menuitemradio", menu).find((item) => {
      return item.getAttribute("title") === email;
    });
    if (!account) {
      throw new Error(`Expected Google Drive account ${email}`);
    }
    return account;
  });
}

async function cancelGooglePicker() {
  click(await findFastControl("button", "Cancel", await findGooglePicker()));
}

test("saved Drive accounts open with server authorization and preserve keyboard switching", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  mockDriveAccounts(() => {
    return [personalDrive, workDrive];
  });
  context.mocks.api(
    googleDrivePickerContract.getSession,
    ({ body, respond }) => {
      const connectionId = body.connectionId ?? "";
      expect([personalDrive.connectionId, workDrive.connectionId]).toContain(
        connectionId,
      );
      return respond(200, {
        kind: "ready",
        connectionId,
        accessToken:
          connectionId === personalDrive.connectionId
            ? "personal-token"
            : "work-token",
        expiresAt: "2027-01-01T00:00:00.000Z",
      });
    },
  );
  await setupPage({ context, path: "/" });
  await clickUploadFromDrive();
  click(await findDriveAccount(personalDrive.externalEmail));
  await cancelGooglePicker();
  await clickUploadFromDrive();
  await cancelGooglePicker();

  const menu = await openAddMenu();
  const switchAccount = await findFastControl(
    "menuitem",
    "Switch account",
    menu,
  );
  switchAccount.focus();
  await userEvent.keyboard("{ArrowRight}");
  expect(menu).toBeVisible();
  await expect(
    findDriveAccount(personalDrive.externalEmail),
  ).resolves.toHaveFocus();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(switchAccount).toHaveFocus();
    expect(screen.queryByRole("menu", { name: "Switch account" })).toBeNull();
  });
  expect(menu).toBeVisible();
  await userEvent.keyboard("{Escape}");
  await expect(findFastControl("button", "Add")).resolves.toHaveFocus();

  const reopened = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", reopened));
  await expect(
    findDriveAccount(personalDrive.externalEmail),
  ).resolves.toHaveAttribute("aria-checked", "true");
  click(await findDriveAccount(workDrive.externalEmail));
  await cancelGooglePicker();
  await clickUploadFromDrive();
  await cancelGooglePicker();
  expect(sdk.accessTokens).toStrictEqual([
    "personal-token",
    "personal-token",
    "work-token",
    "work-token",
  ]);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

function rememberOnlySavedDriveAccount() {
  const sdk = installGoogleSdk(context);
  configurePicker();
  mockDriveAccounts(() => {
    return [personalDrive];
  });
  context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
    return respond(200, {
      kind: "ready",
      connectionId: personalDrive.connectionId,
      accessToken: "personal-token",
      expiresAt: "2027-01-01T00:00:00.000Z",
    });
  });
  return sdk;
}

async function openSplitDriveRow(user: ReturnType<typeof userEvent.setup>) {
  const add = await findFastControl("button", "Add");
  await user.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  // The only saved account is remembered, so the row splits.
  await findFastControl("menuitem", "Switch account", menu);
  const upload = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  await waitFor(() => {
    expect(upload).not.toHaveAttribute("aria-disabled", "true");
  });
  return { add, menu, upload };
}

test("a composer loads Drive accounts and Google SDKs only once Add opens", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  let accountsRequested = false;
  mockDriveAccounts(() => {
    accountsRequested = true;
    return [personalDrive];
  });
  await setupPage({ context, path: "/" });
  await findComposerEditor();
  expect(sdk.scriptRequests).toStrictEqual([]);
  expect(accountsRequested).toBeFalsy();

  const menu = await openAddMenu();
  await expect(
    findFastControl("menuitem", "Switch account", menu),
  ).resolves.toBeInTheDocument();
  // Both scripts are still loading when the menu reopens.
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(menu).not.toBeInTheDocument();
  });
  await openAddMenu();
  expect([...sdk.scriptRequests].sort()).toStrictEqual([
    "https://accounts.google.com/gsi/client",
    "https://apis.google.com/js/api.js",
  ]);
});

function mockDriveRefresh(
  nextAccounts: MemberConnectorOverviewEntry["accounts"],
) {
  const refreshed = context.mocks.deferred<void>();
  let refreshing = false;
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    async ({ respond }) => {
      if (refreshing) {
        await refreshed.promise;
      }
      return respond(200, [
        {
          target: { kind: "builtin", connectorSlug: "google-drive" },
          label: "Google Drive",
          icon: null,
          hasPermissions: false,
          accounts: refreshing ? nextAccounts : [personalDrive],
        },
      ]);
    },
  );
  return {
    start() {
      refreshing = true;
    },
    finish() {
      refreshed.resolve();
    },
  };
}

async function closeInitialDriveMenu() {
  const user = userEvent.setup();
  await openSplitDriveRow(user);
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("menu", { name: "Add" })).toBeNull();
  });
}

test("reopening Add keeps the last Drive account list while it refreshes", async () => {
  installGoogleSdk(context);
  configurePicker();
  const refresh = mockDriveRefresh([personalDrive, workDrive]);
  await setupPage({ context, path: "/" });
  await closeInitialDriveMenu();
  refresh.start();
  const menu = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", menu));
  await expect(
    findDriveAccount(personalDrive.externalEmail),
  ).resolves.toHaveAttribute("aria-checked", "true");
  expect(screen.queryByText(workDrive.externalEmail)).not.toBeInTheDocument();

  await act(() => {
    refresh.finish();
  });
  await expect(
    findDriveAccount(workDrive.externalEmail),
  ).resolves.toBeInTheDocument();
});

test("a refresh cannot switch a clicked Drive action to a different account", async () => {
  installGoogleSdk(context);
  configurePicker();
  const refresh = mockDriveRefresh([workDrive]);
  context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
    return respond(200, {
      kind: "ready",
      connectionId: workDrive.connectionId,
      accessToken: "work-token",
      expiresAt: "2027-01-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path: "/" });
  await closeInitialDriveMenu();
  refresh.start();
  await clickUploadFromDrive();
  await act(() => {
    refresh.finish();
  });
  await expect(
    screen.findByText(/^Couldn't open Google Drive/),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByRole("dialog", { name: "Google file picker" }),
  ).toBeNull();
});

test("keyboard focus moves the highlight onto a remembered Drive row's action", async () => {
  const sdk = rememberOnlySavedDriveAccount();
  await setupPage({ context, path: "/" });
  const user = userEvent.setup();
  const { add, menu, upload } = await openSplitDriveRow(user);
  const attach = await findFastControl("menuitem", "Attach", menu);
  await user.keyboard("{Home}");
  expect(attach).toHaveAttribute("data-highlighted");
  await user.keyboard("{ArrowDown}");
  expect(upload).toHaveFocus();
  expect(upload).toHaveAttribute("data-highlighted");
  expect(attach).not.toHaveAttribute("data-highlighted");
  expect(screen.queryByRole("tooltip")).toBeNull();

  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
  expect(screen.queryByRole("menu", { name: "Add" })).toBeNull();

  const reopened = await openSplitDriveRow(user);
  await user.keyboard("{Home}{ArrowDown}");
  expect(reopened.upload).toHaveFocus();
  await user.keyboard("{Enter}");
  await cancelGooglePicker();
  expect(sdk.accessTokens).toStrictEqual(["personal-token"]);
});

test("hovering a remembered Drive action names the account it will use", async () => {
  const sdk = rememberOnlySavedDriveAccount();
  await setupPage({ context, path: "/" });
  const user = userEvent.setup();
  const { add, upload } = await openSplitDriveRow(user);
  await user.hover(within(upload).getByText("Upload from Google Drive"));
  // The tooltip opens after a deliberate 500ms hover delay.
  const tooltip = await screen.findByRole("tooltip", {}, { timeout: 2000 });
  expect(tooltip).toHaveTextContent(personalDrive.externalEmail);

  // The tooltip only names the account; clicking it does not upload.
  click(tooltip);
  expect(add).toHaveAttribute("aria-expanded", "true");

  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("menu", { name: "Add" })).toBeNull();
  });
  expect(
    screen.queryByRole("dialog", { name: "Google file picker" }),
  ).toBeNull();
  expect(sdk.accessTokens).toHaveLength(0);
});

test("a Drive account list opened while accounts load stays open as the row splits", async () => {
  installGoogleSdk(context);
  configurePicker();
  const loaded = context.mocks.deferred<void>();
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    async ({ respond }) => {
      await loaded.promise;
      return respond(200, [
        {
          target: { kind: "builtin", connectorSlug: "google-drive" },
          label: "Google Drive",
          icon: null,
          hasPermissions: false,
          accounts: [personalDrive],
        },
      ]);
    },
  );
  await setupPage({ context, path: "/" });
  await clickUploadFromDrive();
  await findDriveMenu();
  await act(() => {
    loaded.resolve();
  });
  await findFastControl("menuitem", "Switch account");
  await expect(findDriveMenu()).resolves.toBeVisible();
  await expect(
    findDriveAccount(personalDrive.externalEmail),
  ).resolves.toHaveAttribute("aria-checked", "true");
});

test("linking a temporarily authorized Drive account shows one selected row and reuses the connection", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  mockGoogleDriveIdentity({ [accountB]: "Personal@example.test" });
  let accounts: MemberConnectorOverviewEntry["accounts"] = [];
  mockDriveAccounts(() => {
    return accounts;
  });
  context.mocks.api(
    googleDrivePickerContract.getSession,
    ({ body, respond }) => {
      expect(body.connectionId).toBe(personalDrive.connectionId);
      return respond(200, {
        kind: "ready",
        connectionId: personalDrive.connectionId,
        accessToken: "saved-token",
        expiresAt: "2027-01-01T00:00:00.000Z",
      });
    },
  );
  await setupPage({ context, path: "/" });
  await launchPicker();
  await cancelGooglePicker();

  accounts = [workDrive, personalDrive];
  const menu = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", menu));
  const driveMenu = await findDriveMenu();
  const account = await findDriveAccount(personalDrive.externalEmail);
  expect(queryAllByRoleFast("menuitemradio", driveMenu)).toHaveLength(2);
  expect(account).toHaveAttribute("aria-checked", "true");

  click(await findFastControl("menuitem", "Upload from Google Drive", menu));
  await cancelGooglePicker();
  expect(sdk.initTokenClient).toHaveBeenCalledTimes(1);
  expect(sdk.accessTokens).toStrictEqual([accountB, "saved-token"]);
});

test("a temporary Drive account stays available on the tab across composers and expires", async () => {
  let clock = new Date("2026-12-03T00:00:00Z").getTime();
  mockNow(() => {
    return clock;
  }, context.signal);
  const sdk = installGoogleSdk(context);
  configurePicker();
  mockDriveAccounts(() => {
    return [personalDrive, workDrive];
  });
  await setupPage({ context, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", "Okou"));
  await findComposerEditor();

  await clickUploadFromDrive();
  await chooseAnotherGoogleAccount();
  await cancelGooglePicker();
  expect(sdk.initTokenClient).toHaveBeenCalledTimes(1);

  window.history.back();
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", "Okou"));
  await findComposerEditor();
  const reopened = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", reopened));
  await expect(
    findDriveAccount("outside@example.test"),
  ).resolves.toHaveAttribute("aria-checked", "true");
  click(await findDriveAccount("outside@example.test"));
  await cancelGooglePicker();
  expect(sdk.initTokenClient).toHaveBeenCalledTimes(1);
  expect(sdk.accessTokens).toStrictEqual([accountB, accountB]);

  clock += 3_600_000;
  await clickUploadFromDrive();
  await findDriveMenu();
  expect(screen.queryByText("outside@example.test")).not.toBeInTheDocument();
});

test("an incompatible saved account reports failure without opening Google authorization", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  mockDriveAccounts(() => {
    return [personalDrive];
  });
  context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
    return respond(200, {
      kind: "authorize",
      connectionId: personalDrive.connectionId,
      authMethod: "oauth",
    });
  });
  await setupPage({ context, path: "/" });
  const menu = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", menu));
  click(await findDriveAccount(personalDrive.externalEmail));
  await expect(
    screen.findByText(/^Couldn't open Google Drive/),
  ).resolves.toBeInTheDocument();
  expect(sdk.accessTokens).toHaveLength(0);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("Picker authorizes independently and sends the uploaded file using the normal attachment path", async () => {
  const sdk = installGoogleSdk(context, { token: accountB });
  configurePicker();
  let connectorSessions = 0;
  context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
    connectorSessions += 1;
    return respond(200, {
      kind: "ready",
      connectionId: "a0000000-0000-4000-a000-000000000821",
      accessToken: "connector-account-a",
      expiresAt: "2027-01-01T00:00:00.000Z",
    });
  });
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    onSendRequest(body) {
      sent.resolve(body.userMessage);
    },
  });
  context.mocks.upload.success(selectedFile);
  context.mocks.http.get(selectedDriveUrl, ({ request }) => {
    expect(request.headers.get("Authorization")).toBe("Bearer " + accountB);
    expect(request.headers.get("X-Goog-Drive-Resource-Keys")).toBe(
      "selected-file/planning-resource-key",
    );
    return new HttpResponse(selectedBytes);
  });
  context.mocks.http.put(
    `https://mock-upload.r2.test/${selectedFile.id}`,
    async ({ request }) => {
      expect(request.headers.has("Authorization")).toBeFalsy();
      await expect(request.text()).resolves.toBe(selectedBytes);
      return new HttpResponse(null, { status: 200 });
    },
  );
  await setupPage({ context, path: RUN_PATH });
  const picker = await launchPicker();
  expect(sdk.initTokenClient).toHaveBeenCalledWith(
    expect.objectContaining({
      scope: "https://www.googleapis.com/auth/drive.file",
      include_granted_scopes: false,
    }),
  );
  expect(sdk.accessTokens).toStrictEqual([accountB]);
  expect(connectorSessions).toBe(0);
  click(await findFastControl("button", "Select Planning brief", picker));
  await expect(
    findFastControl("button", "Remove Planning brief"),
  ).resolves.toBeEnabled();
  const send = await findFastControl("button", "Send");
  await waitFor(() => {
    expect(send).toBeEnabled();
  });
  click(send);
  await expect(sent.promise).resolves.toMatchObject({
    parts: [
      {
        type: "file",
        fileId: selectedFile.id,
        filenameSnapshot: selectedFile.filename,
      },
    ],
  });
});

test("canceling the Drive Picker leaves no attachments", async () => {
  installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/" });
  const picker = await launchPicker();
  click(await findFastControl("button", "Cancel", picker));
  expect(picker).not.toBeInTheDocument();
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("leaving the composer closes Google Picker and ignores a late selection", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/workflows" });
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("link", "Okou"));
  await findComposerEditor();
  const picker = await launchPicker();

  window.history.back();
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  expect(picker).not.toBeInTheDocument();
  await act(() => {
    sdk.selectAfterDisposal();
  });
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("canceling while Drive bytes are pending leaves the composer usable", async () => {
  installGoogleSdk(context);
  configurePicker();
  const requested = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.http.get(selectedDriveUrl, async () => {
    requested.resolve();
    await received.promise;
    return new HttpResponse(selectedBytes);
  });
  await setupPage({ context, path: "/" });
  const picker = await launchPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await requested.promise;
  await expect(
    screen.findByRole("progressbar", { name: "Loading Planning brief" }),
  ).resolves.not.toHaveAttribute("aria-valuenow");
  click(await findFastControl("button", "Cancel upload Planning brief"));
  await act(() => {
    received.resolve();
  });
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
  expect(
    screen.queryByText("Couldn't get Planning brief from Google Drive."),
  ).not.toBeInTheDocument();
});

test("an inaccessible Drive selection reports a Drive download failure", async () => {
  installGoogleSdk(context);
  configurePicker();
  context.mocks.http.get(selectedDriveUrl, () => {
    return new HttpResponse(null, { status: 403 });
  });
  await setupPage({ context, path: "/" });
  const picker = await launchPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await expect(
    screen.findByText("Couldn't get Planning brief from Google Drive."),
  ).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Remove Planning brief")).toBeNull();
});

function holdDriveDownload() {
  installGoogleSdk(context);
  configurePicker();
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.http.get(selectedDriveUrl, async ({ request }) => {
    started.resolve(request.signal);
    await release.promise;
    return new HttpResponse(selectedBytes);
  });
  return { started, release };
}

test("A picked Drive file keeps uploading for its original chat after switching chats", async () => {
  const first = continuityThread(989, 1, "Planning");
  const second = continuityThread(989, 2, "Unrelated notes");
  const workspace = installContinuityWorkspace(context, {
    caseId: 989,
    threads: [first, second],
  });
  const { started, release } = holdDriveDownload();
  const uploaded = context.mocks.deferred<string>();
  context.mocks.upload.success(selectedFile);
  context.mocks.http.put(
    `https://mock-upload.r2.test/${selectedFile.id}`,
    async ({ request }) => {
      uploaded.resolve(await request.text());
      return new HttpResponse(null, { status: 200 });
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: "/chats/" + first.id,
  });
  const picker = await launchPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  try {
    const download = await started.promise;
    await findFastControl("button", "Cancel upload Planning brief");
    click(continuitySidebarLink(second.id));
    await screen.findByText("Unrelated notes", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    expect(download.aborted).toBeFalsy();
    expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
    await fill(await findComposerEditor(), "Notes for this chat only");
  } finally {
    release.resolve();
  }
  await expect(uploaded.promise).resolves.toBe(selectedBytes);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Notes for this chat only",
  );
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
  click(continuitySidebarLink(first.id));
  await screen.findByText("Planning", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(
    findFastControl("button", "Remove Planning brief"),
  ).resolves.toBeEnabled();
});

const driveRuntime = createTestRuntime(context);

test.each(["Drive download", "upload preparation"] as const)(
  "Exiting the application cancels the pending %s for a picked Drive file",
  async (phase) => {
    const download = holdDriveDownload();
    const preparing = context.mocks.deferred<AbortSignal>();
    const release = context.mocks.deferred<void>();
    context.mocks.api(
      uploadsContract.prepare,
      async ({ request, respond, withSignal }) => {
        preparing.resolve(request.signal);
        await withSignal(release.promise);
        return respond(200, {
          ...selectedFile,
          uploadUrl: `https://mock-upload.r2.test/${selectedFile.id}`,
          uploadHeaders: {},
        });
      },
    );
    await setupPage({ context: driveRuntime, path: "/" });
    const picker = await launchPicker();
    click(await findFastControl("button", "Select Planning brief", picker));
    try {
      const request = await download.started.promise;
      if (phase === "upload preparation") {
        download.release.resolve();
      }
      const pending =
        phase === "Drive download" ? request : await preparing.promise;
      expect(pending.aborted).toBeFalsy();
      driveRuntime.dispose();
      expect(pending.aborted).toBeTruthy();
    } finally {
      if (!download.release.settled()) {
        download.release.resolve();
      }
      release.resolve();
    }
  },
);

test("Drive remediation asks to connect the regular Drive account without a temporary browser token", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
    expect(params.connectorSlug).toBe("google-drive");
    return respond(200, { connector: googleDriveCatalogItem("not-connected") });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.GoogleDriveOAuthRemediation]: true },
  });
  await clickUploadFromDrive();
  await chooseGoogleAccount();
  const dialog = await screen.findByRole("dialog", {
    name: "Connect Google Drive",
  });
  await expect(
    findFastControl("button", "Connect Google Drive", dialog),
  ).resolves.toBeEnabled();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Connect Google Drive" }),
    ).not.toBeInTheDocument();
  });
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
  expect(sdk.accessTokens).toStrictEqual([]);
});

function configureMemberPicker(
  precedingFiles: google.picker.DocumentObject[] = [],
) {
  const sdk = installGoogleSdk(context, { resourceKey: false, precedingFiles });
  configurePicker();
  mockDriveAccounts(() => {
    return [personalDrive, workDrive];
  });
  context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
    return respond(200, {
      kind: "ready",
      connectionId: personalDrive.connectionId,
      accessToken: "picker-user",
      expiresAt: "2027-01-01T00:00:00.000Z",
    });
  });
  return sdk;
}

async function selectMemberFiles() {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: { [FeatureSwitchKey.GoogleDriveOAuthRemediation]: true },
  });
  await selectPersonalFile();
}

async function selectPersonalFile() {
  await clickUploadFromDrive();
  click(await findDriveAccount(personalDrive.externalEmail));
  const picker = await findGooglePicker();
  click(await findFastControl("button", "Select Planning brief", picker));
}

test("in a remediated Chat, Picker opens with ordinary OAuth and imports supported bytes through the member API", async () => {
  const sdk = configureMemberPicker();
  const downloads: unknown[] = [];
  context.mocks.api(googleDrivePickerContract.download, ({ respond, body }) => {
    downloads.push(body);
    return respond(200, { kind: "file", content: btoa(selectedBytes) });
  });
  context.mocks.upload.success(selectedFile);
  const uploaded = context.mocks.deferred<string>();
  context.mocks.http.put(
    `https://mock-upload.r2.test/${selectedFile.id}`,
    async ({ request }) => {
      uploaded.resolve(await request.text());
      return new HttpResponse(null, { status: 200 });
    },
  );
  await selectMemberFiles();
  await expect(uploaded.promise).resolves.toBe(selectedBytes);
  expect(downloads).toStrictEqual([
    {
      connectionId: personalDrive.connectionId,
      chatThreadId: RUN_THREAD_ID,
      fileId: "selected-file",
    },
  ]);
  expect(sdk.accessTokens).toStrictEqual(["picker-user"]);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

function downloadPrompt(requestId: string) {
  return {
    error: {
      code: "GOOGLE_DRIVE_REVIEW_REQUIRED",
      message: "Approve this download",
    },
    approval: {
      requestId,
      email: personalDrive.externalEmail,
      toolName: "download_file_content" as const,
      payload: {
        v: 1 as const,
        source: "google-workspace-drive-mcp",
        message: "Download this file?",
        requestedSchema: {
          type: "object" as const,
          properties: {
            approval_choice: {
              type: "string" as const,
              enum: ["ALLOW_ONCE", "DENY_ONCE"],
            },
          },
          required: ["approval_choice"],
        },
      },
    },
  };
}

test("a replacement session can review a new file without inheriting the prior question", async () => {
  configureMemberPicker();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  context.mocks.api(googleDrivePickerContract.download, ({ respond }) => {
    return respond(403, downloadPrompt(crypto.randomUUID()));
  });
  const user = { id: "picker-owner", fullName: "Picker owner" };
  await setupPage({
    context,
    path: RUN_PATH,
    auth: { user, session: { id: "original", token: "first" } },
    featureSwitches: { [FeatureSwitchKey.GoogleDriveOAuthRemediation]: true },
  });
  await selectPersonalFile();
  const question = await screen.findByRole("dialog", {
    name: "Upload from Google Drive",
  });
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(user, { id: "replacement", token: "second" });
    clerk.stateChanged();
  });
  await waitFor(() => {
    expect(question).not.toBeInTheDocument();
  });
  // The previous selection made this the remembered account.
  await clickUploadFromDrive();
  const picker = await findGooglePicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  const fresh = await screen.findByRole("dialog", {
    name: "Upload from Google Drive",
  });
  expect(within(fresh).getByText("Planning brief")).toBeInTheDocument();
  await userEvent.keyboard("{Escape}");
});

test.each(["dismiss", "deny"] as const)(
  "Picker keeps the next file's approval independent after %s",
  async (action) => {
    configureMemberPicker([
      {
        id: "notes",
        name: "Notes",
        mimeType: "application/pdf",
        sizeBytes: 128,
      },
    ]);
    const notes = crypto.randomUUID();
    const brief = crypto.randomUUID();
    const answers: unknown[] = [];
    context.mocks.api(
      googleDrivePickerContract.download,
      ({ respond, body }) => {
        if (body.answer) {
          answers.push({ fileId: body.fileId, ...body.answer });
          if (body.answer.choice === "DENY_ONCE") {
            return respond(403, {
              error: { code: "FORBIDDEN", message: "Denied" },
            });
          }
          return respond(200, { kind: "file", content: btoa(selectedBytes) });
        }
        return respond(
          403,
          downloadPrompt(body.fileId === "notes" ? notes : brief),
        );
      },
    );
    context.mocks.upload.success(selectedFile);
    await selectMemberFiles();
    const dialog = () => {
      return screen.getByRole("dialog", { name: "Upload from Google Drive" });
    };
    await waitFor(() => {
      expect(within(dialog()).getByText("Notes")).toBeInTheDocument();
    });
    if (action === "dismiss") {
      await userEvent.keyboard("{Escape}");
    } else {
      click(await findFastControl("button", "Deny", dialog()));
    }
    await waitFor(() => {
      expect(within(dialog()).getByText("Planning brief")).toBeInTheDocument();
    });
    click(await findFastControl("button", "Allow once", dialog()));
    await expect(
      findFastControl("button", "Remove Planning brief"),
    ).resolves.toBeEnabled();
    expect(screen.queryByText("Notes")).not.toBeInTheDocument();
    expect(answers).toStrictEqual([
      ...(action === "deny"
        ? [{ fileId: "notes", requestId: notes, choice: "DENY_ONCE" }]
        : []),
      { fileId: "selected-file", requestId: brief, choice: "ALLOW_ONCE" },
    ]);
  },
);

test("leaving a connection dialog preserves the pending file review for its original chat", async () => {
  const first = continuityThread(990, 1, "Earlier chat");
  const second = continuityThread(990, 2, "Project brief");
  const workspace = installContinuityWorkspace(context, {
    caseId: 990,
    threads: [first, second],
  });
  configureMemberPicker();
  const requestId = crypto.randomUUID();
  const release = context.mocks.deferred<void>();
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: googleDriveCatalogItem("not-connected") });
  });
  context.mocks.api(
    googleDrivePickerContract.download,
    async ({ respond, body, withSignal }) => {
      if (!body.answer) {
        await withSignal(release.promise);
        return respond(403, downloadPrompt(requestId));
      }
      expect(body.chatThreadId).toBe(second.id);
      expect(body.answer).toStrictEqual({ requestId, choice: "ALLOW_ONCE" });
      return respond(200, { kind: "file", content: btoa(selectedBytes) });
    },
  );
  context.mocks.upload.success(selectedFile);
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: "/chats/" + first.id,
    featureSwitches: { [FeatureSwitchKey.GoogleDriveOAuthRemediation]: true },
  });
  click(continuitySidebarLink(second.id));
  await screen.findByText("Project brief", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await selectPersonalFile();
  await findFastControl("button", "Cancel upload Planning brief");
  const menu = await openAddMenu();
  click(await findFastControl("menuitem", "Switch account", menu));
  await chooseAnotherGoogleAccount();
  await screen.findByRole("dialog", { name: "Connect Google Drive" });
  await act(() => {
    release.resolve();
  });
  window.history.back();
  await screen.findByText("Earlier chat", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  const review = await screen.findByRole("dialog", {
    name: "Upload from Google Drive",
  });
  expect(within(review).getByText("Planning brief")).toBeInTheDocument();
  click(await findFastControl("button", "Allow once", review));
  click(continuitySidebarLink(second.id));
  await expect(
    findFastControl("button", "Remove Planning brief"),
  ).resolves.toBeEnabled();
});
