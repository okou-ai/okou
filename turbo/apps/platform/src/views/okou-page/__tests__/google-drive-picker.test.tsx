import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import {
  googleDrivePickerContract,
  type GoogleDrivePickerSession,
} from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
  RUN_THREAD_ID,
  selectPassage,
} from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { googleDriveCatalogItem } from "./chat-navigation-artifact-test-helpers.ts";
import {
  mockOAuthCompletions,
  mockSavedConnectorAccounts,
} from "./connector-page-test-helpers.ts";
import { installGoogleSdk } from "./google-drive-picker-test-helpers.ts";

const context = testContext();
const config = Object.freeze({
  clientId: "demo-client",
  appId: "123456789",
  developerKey: "demo-browser-key",
});
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.GoogleDrivePicker]: true,
});
const connectionId = "a0000000-0000-4000-a000-000000000821";
const otherConnectionId = "a0000000-0000-4000-a000-000000000822";
const driveTarget = { kind: "builtin", connectorSlug: "google-drive" } as const;

function readySession(accessToken = "connector-access-token") {
  return {
    kind: "ready" as const,
    connectionId,
    accessToken,
    expiresAt: "2027-01-01T00:00:00.000Z",
  };
}

function configurePicker(
  readSession: () =>
    GoogleDrivePickerSession | Promise<GoogleDrivePickerSession> = readySession,
  chatThreadId?: string,
) {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
  context.mocks.api(
    googleDrivePickerContract.getSession,
    async ({ body, respond }) => {
      expect(body).toStrictEqual(chatThreadId ? { chatThreadId } : {});
      return respond(200, await readSession());
    },
  );
}

function configureCatalog(
  status: "not-connected" | "reconnect-required" = "not-connected",
) {
  context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
    return params.connectorSlug === "google-drive"
      ? respond(200, { connector: googleDriveCatalogItem(status) })
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown connector" },
        });
  });
}

async function openAddMenu(container: ParentNode = document.body) {
  click(await findFastControl("button", "Add", container));
  return await screen.findByRole("menu", { name: "Add" });
}

async function findReadyPickerItem(menu: HTMLElement) {
  const item = await findFastControl("menuitem", "Google Drive (demo)", menu);
  await waitFor(() => {
    expect(item).not.toHaveAttribute("aria-disabled", "true");
  });
  return item;
}

async function launchPicker(container: ParentNode = document.body) {
  const menu = await openAddMenu(container);
  click(await findReadyPickerItem(menu));
}

async function openPicker() {
  await setupPage({ context, path: "/", featureSwitches });
  await launchPicker();
}

function findPicker() {
  return screen.findByRole("dialog", { name: "Google file picker" });
}

function expectSelectedMetadata() {
  expect(screen.getByText("Planning brief").closest("a")).toHaveAttribute(
    "href",
    "https://drive.google.com/file/d/selected-file/view",
  );
  expect(screen.getByText("application/pdf")).toBeInTheDocument();
}

test("the default-off add menu keeps local attachments without offering Google Drive", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.GoogleDrivePicker]: false },
  });
  const menu = await openAddMenu();
  await expect(
    findFastControl("menuitem", "Attach", menu),
  ).resolves.toBeInTheDocument();
  expect(
    queryFastControl("menuitem", "Google Drive (demo)", menu),
  ).not.toBeInTheDocument();
});

test("reusable Connector sessions open Picker directly with revalidated tokens on every selection", async () => {
  const sdk = installGoogleSdk(context);
  const browser = context.mocks.browser.open();
  let accessToken = "prepared-token";
  configurePicker(() => {
    return readySession(accessToken);
  });
  await setupPage({ context, path: "/", featureSwitches });
  const firstItem = await findReadyPickerItem(await openAddMenu());
  accessToken = "revalidated-token";
  click(firstItem);
  const firstPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["revalidated-token"]);
  click(await findFastControl("button", "Select Planning brief", firstPicker));
  await screen.findByText("Planning brief");
  expectSelectedMetadata();
  expect(
    screen.getByText(/does not import files into your chat/),
  ).toBeInTheDocument();
  expect(firstPicker).not.toBeInTheDocument();
  await expect(
    screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
  ).resolves.toBeInTheDocument();

  const nextItem = await findReadyPickerItem(await openAddMenu());
  accessToken = "refreshed-connector-token";
  click(nextItem);
  const nextPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual([
    "revalidated-token",
    "refreshed-connector-token",
  ]);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
  expect(browser.calls).toStrictEqual([]);
  click(await findFastControl("button", "Cancel", nextPicker));
  expectSelectedMetadata();
});

test("session preparation and revalidation carry the existing chat thread", async () => {
  installGoogleSdk(context);
  configurePicker(readySession, RUN_THREAD_ID);
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Use the current chat's Drive account"),
  });
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  await findComposerEditor();
  await launchPicker();
  const picker = await findPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await screen.findByText("Planning brief");
  expectSelectedMetadata();
  expect(picker).not.toBeInTheDocument();
});

test.each(["cancel", "failed revalidation"] as const)(
  "a later %s preserves selected metadata and leaves the composer usable",
  async (outcome) => {
    installGoogleSdk(context);
    configurePicker();
    let unavailable = false;
    context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
      return unavailable
        ? respond(503, {
            error: { code: "UNAVAILABLE", message: "Drive is unavailable" },
          })
        : respond(200, readySession());
    });
    await openPicker();
    const initialPicker = await findPicker();
    click(
      await findFastControl("button", "Select Planning brief", initialPicker),
    );
    await screen.findByText("Planning brief");

    const nextItem = await findReadyPickerItem(await openAddMenu());
    unavailable = outcome === "failed revalidation";
    click(nextItem);
    if (outcome === "cancel") {
      const picker = await findPicker();
      click(await findFastControl("button", "Cancel", picker));
    } else {
      await screen.findByRole("alert");
    }
    expectSelectedMetadata();
    const editor = await findComposerEditor();
    await fill(editor, "Continue with local notes");
    expect(editor).toHaveTextContent("Continue with local notes");
    unavailable = false;
    await expect(
      findReadyPickerItem(await openAddMenu()),
    ).resolves.toBeInTheDocument();
  },
);

test("cancelling the first Google selection returns to a usable composer and Add menu", async () => {
  installGoogleSdk(context);
  configurePicker();
  await openPicker();
  const picker = await findPicker();
  click(await findFastControl("button", "Cancel", picker));
  const editor = await findComposerEditor();
  await fill(editor, "Continue without a Drive selection");
  expect(editor).toHaveTextContent("Continue without a Drive selection");
  await expect(
    findReadyPickerItem(await openAddMenu()),
  ).resolves.toBeInTheDocument();
});

test("keyboard selection opens Picker directly and preserves the Add trigger", async () => {
  installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const add = await findFastControl("button", "Add");
  await userEvent.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  await findReadyPickerItem(menu);
  await userEvent.keyboard("{Home}{ArrowDown}");
  await expect(
    findFastControl("menuitem", "Google Drive (demo)", menu),
  ).resolves.toHaveFocus();
  await userEvent.keyboard("{Enter}");
  const picker = await findPicker();
  click(await findFastControl("button", "Cancel", picker));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
});

test("an unconnected Drive session uses the existing Composer connection guide without loading Google SDKs", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker(() => {
    return { kind: "connect" };
  });
  configureCatalog();
  await openPicker();
  const guide = await screen.findByRole("dialog", { name: "Google Drive" });
  await expect(
    findFastControl("button", "Connect", guide),
  ).resolves.toBeEnabled();
  expect(sdk.scriptRequests).toStrictEqual([]);
  click(await findFastControl("button", "Close", guide));
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("a Drive session needing an account opens the existing account manager", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker(() => {
    return { kind: "account-required" };
  });
  configureCatalog();
  const accounts = [
    connectorAccountFixture(driveTarget, {
      id: connectionId,
      displayName: "Work Drive",
      isDefault: false,
    }),
    connectorAccountFixture(driveTarget, {
      id: otherConnectionId,
      displayName: "Personal Drive",
      isDefault: false,
    }),
  ];
  mockSavedConnectorAccounts(context, () => {
    return accounts;
  });
  await openPicker();
  const manager = await screen.findByRole("dialog", {
    name: "Manage Google Drive accounts",
  });
  await within(manager).findByRole("group", { name: "Work Drive" });
  expect(
    within(manager).getByRole("group", { name: "Personal Drive" }),
  ).toBeInTheDocument();
  expect(sdk.scriptRequests).toStrictEqual([]);
  expect(location.pathname).toBe("/");
});

async function reconnectPicker(sessionConnectionId: string) {
  const sdk = installGoogleSdk(context);
  let authorized = false;
  configurePicker(() => {
    return authorized
      ? {
          ...readySession("reconnected-token"),
          connectionId: sessionConnectionId,
        }
      : { kind: "authorize", connectionId, authMethod: "oauth" };
  });
  configureCatalog("reconnect-required");
  const attemptId = crypto.randomUUID();
  const completed = mockOAuthCompletions(context);
  const startResponse = context.mocks.deferred<void>();
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  const browser = context.mocks.browser.open(popup);
  const authorizationUrl = "https://accounts.example.test/drive/reconnect";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    async ({ body, params, respond }) => {
      expect(params.connectorSlug).toBe("google-drive");
      expect(body).toMatchObject({
        authMethod: "oauth",
        account: { intent: "reconnect", connectionId },
        callbackTarget: "app",
      });
      await startResponse.promise;
      return respond(200, { authorizationUrl, oauthAttemptId: attemptId });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, query, respond }) => {
      return params.connectionId === connectionId &&
        query.kind === "builtin" &&
        query.connectorSlug === "google-drive"
        ? respond(
            200,
            connectorAccountFixture(driveTarget, { id: connectionId }),
          )
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown Drive account" },
          });
    },
  );
  await setupPage({ context, path: "/", featureSwitches });
  const item = await findReadyPickerItem(await openAddMenu());
  click(item);
  expect(browser.calls.at(-1)).toMatchObject({ target: "_blank" });
  startResponse.resolve();
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  authorized = true;
  completed.set(attemptId, connectionId);
  popup.close();
  context.mocks.ably.trigger("connector:changed", {
    connectorSlug: "google-drive",
  });
  return sdk;
}

test("exact-account Drive reconnect starts immediately and resumes Picker for that account", async () => {
  const sdk = await reconnectPicker(connectionId);
  const picker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["reconnected-token"]);
  click(await findFastControl("button", "Select Planning brief", picker));
  await screen.findByText("Planning brief");
  expectSelectedMetadata();
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("a different refreshed account cannot resume the intended Drive selection", async () => {
  const sdk = await reconnectPicker(otherConnectionId);
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Could not open Google Drive",
  );
  expect(sdk.accessTokens).toStrictEqual([]);
  const editor = await findComposerEditor();
  await fill(editor, "Keep working with the intended Drive account");
  expect(editor).toHaveTextContent(
    "Keep working with the intended Drive account",
  );
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("dismissing a Fork composer cancels its pending session before a late response", async () => {
  installGoogleSdk(context);
  const response = context.mocks.deferred<GoogleDrivePickerSession>();
  const requested = context.mocks.deferred<void>();
  const responded = context.mocks.deferred<void>();
  let revalidating = false;
  configurePicker(async () => {
    if (!revalidating) {
      return readySession();
    }
    requested.resolve();
    const session = await response.promise;
    responded.resolve();
    return session;
  });
  const passage = "The launch plan has three careful stages";
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation(passage),
  });
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  const original = await findComposerEditor();
  await fill(original, "Keep the source notes");
  await screen.findByText(passage);
  await selectPassage(passage);
  click(await findFastControl("button", /^Fork/i));
  const fork = await screen.findByRole("dialog");
  await within(fork).findByRole("textbox", { name: "Message" });
  const item = await findReadyPickerItem(await openAddMenu(fork));
  revalidating = true;
  click(item);
  await requested.promise;
  click(await findFastControl("button", "Close", fork));
  await findFastControl("button", "Add");
  expect(fork).not.toBeInTheDocument();
  response.resolve(readySession());
  await responded.promise;
  expect(location.pathname).toBe(RUN_PATH);
  expect(original).toHaveTextContent("Keep the source notes");
  await fill(original, "Keep the source notes and continue here");
  expect(original).toHaveTextContent("Keep the source notes and continue here");
  expect(original).toHaveFocus();
  expect(
    screen.queryByRole("dialog", { name: "Google file picker" }),
  ).not.toBeInTheDocument();
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("browser navigation disposes an open Picker and ignores its late selection", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/workflows", featureSwitches });
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", /^New chat/));
  await findComposerEditor();
  await launchPicker();
  const picker = await findPicker();
  window.history.back();
  const workflows = await screen.findByRole("heading", { name: "Workflows" });
  expect(picker).not.toBeInTheDocument();
  await act(() => {
    sdk.selectAfterDisposal();
  });
  expect(workflows).toBeInTheDocument();
  expect(location.pathname).toBe("/workflows");
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("the Add menu prepares only gapi and waits for the Picker module before enabling selection", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  const item = await findFastControl("menuitem", "Google Drive (demo)", menu);
  const apiScript = await sdk.script();
  expect(item).toHaveAttribute("aria-disabled", "true");
  sdk.loadApi(apiScript);
  const completeModule = await sdk.pickerModule();
  expect(item).toHaveAttribute("aria-disabled", "true");
  await act(() => {
    completeModule();
  });
  click(await findReadyPickerItem(menu));
  const picker = await findPicker();
  expect(sdk.scriptRequests).toStrictEqual([
    "https://apis.google.com/js/api.js",
  ]);
  expect(sdk.accessTokens).toStrictEqual(["connector-access-token"]);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
  click(await findFastControl("button", "Cancel", picker));
  await findComposerEditor();
});

test("leaving the composer releases a pending SDK script and a later visit can prepare again", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/workflows", featureSwitches });
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", /^New chat/));
  await findComposerEditor();
  await openAddMenu();
  const apiScript = await sdk.script();
  window.history.back();
  await screen.findByRole("heading", { name: "Workflows" });
  expect(apiScript).not.toBeInTheDocument();
  sdk.loadApi(apiScript);
  click(await findFastControl("link", /^New chat/));
  await findComposerEditor();
  const menu = await openAddMenu();
  const completeModule = await sdk.pickerModule();
  await act(() => {
    completeModule();
  });
  await expect(findReadyPickerItem(menu)).resolves.toBeInTheDocument();
});

test.each([404, 403] as const)(
  "a %s session response keeps Drive unavailable while local Attach still accepts files",
  async (status) => {
    const sdk = installGoogleSdk(context, { loaded: false });
    const browser = context.mocks.browser.open();
    configurePicker();
    context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
      return respond(status, {
        error: {
          code: status === 404 ? "NOT_FOUND" : "FORBIDDEN",
          message: "Drive session is unavailable",
        },
      });
    });
    const file = new File(["Local notes"], "local-notes.txt", {
      type: "text/plain",
    });
    context.mocks.upload.success({
      id: "30000000-0000-4000-8000-000000000823",
      filename: file.name,
      size: file.size,
      contentType: file.type,
      url: "/artifacts/30000000000040008000000000000823.txt",
    });
    await setupPage({ context, path: "/", featureSwitches });
    const input = await screen.findByLabelText("Attach", {
      selector: 'input[type="file"]',
    });
    const picked = context.mocks.deferred<HTMLInputElement>();
    Object.defineProperty(input, "showPicker", {
      value(this: HTMLInputElement) {
        picked.resolve(this);
      },
    });
    const menu = await openAddMenu();
    await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
      "Google Picker is not configured or could not load",
    );
    await expect(
      findFastControl("menuitem", "Google Drive (demo)", menu),
    ).resolves.toHaveAttribute("aria-disabled", "true");
    click(await findFastControl("menuitem", "Attach", menu));
    const localPicker = await picked.promise;
    await userEvent.upload(localPicker, file);
    await expect(
      screen.findByLabelText("Remove local-notes.txt"),
    ).resolves.toBeEnabled();
    expect(screen.getByText("local-notes.txt")).toBeInTheDocument();
    expect(sdk.scriptRequests).toStrictEqual([]);
    expect(sdk.accessTokens).toStrictEqual([]);
    expect(sdk.initTokenClient).not.toHaveBeenCalled();
    expect(browser.calls).toStrictEqual([]);
  },
);

test("missing Cloud configuration is reported inline and reopening Add retries preparation", async () => {
  installGoogleSdk(context);
  configurePicker();
  let configured = false;
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return configured
      ? respond(200, config)
      : respond(503, {
          error: {
            code: "NOT_CONFIGURED",
            message: "Google Drive Picker is not configured",
          },
        });
  });
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Google Picker is not configured or could not load",
  );
  await expect(
    findFastControl("menuitem", "Google Drive (demo)", menu),
  ).resolves.toHaveAttribute("aria-disabled", "true");
  await userEvent.keyboard("{Escape}");
  configured = true;
  await launchPicker();
  const picker = await findPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await expect(
    screen.findByText("Planning brief"),
  ).resolves.toBeInTheDocument();
});
