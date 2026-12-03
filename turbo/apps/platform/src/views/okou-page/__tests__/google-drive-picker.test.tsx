import { chatThreadDraftContract } from "@okouai/api-contracts/contracts/chat-threads";
import { textContinuityDraft } from "./chat-continuity-test-helpers.ts";
import {
  chatConnectorAccessContract,
  type ChatConnectorOverviewEntry,
} from "@okouai/api-contracts/contracts/chat-connector-access";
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
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
  RUN_THREAD_ID,
  selectPassage,
} from "./chat-capability-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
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
const selectedLink =
  "https://drive.google.com/file/d/selected-file/view?resourcekey=planning-resource-key";
const config = Object.freeze({
  clientId: "demo-client",
  appId: "123456789",
  developerKey: "demo-browser-key",
});
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.GoogleDrivePicker]: true,
});
const DRIVE_FAILURE =
  "Could not open Google Drive. Check popup permissions and the Google Cloud origin settings, then try again.";
const connectionId = "a0000000-0000-4000-a000-000000000821";
const otherConnectionId = "a0000000-0000-4000-a000-000000000822";
const driveTarget = { kind: "builtin", connectorSlug: "google-drive" } as const;

const currentDrive = Object.freeze({
  connectionId,
  displayName: "Work Drive",
  isDefault: true,
  defaultEnabled: true,
  authMethod: "oauth" as const,
  externalId: "work-drive",
  externalUsername: null,
  externalEmail: "work@example.test",
  overrideEnabled: null,
  enabled: true,
});
const personalDrive = Object.freeze({
  ...currentDrive,
  connectionId: otherConnectionId,
  displayName: "Personal Drive",
  externalId: "personal-drive",
  externalEmail: "personal@example.test",
  isDefault: false,
});

function driveAccountOverview(
  accounts: ChatConnectorOverviewEntry["accounts"] = [
    personalDrive,
    currentDrive,
  ],
): ChatConnectorOverviewEntry {
  return {
    target: driveTarget,
    label: "Google Drive",
    icon: null,
    hasPermissions: true,
    accounts,
    currentConnectionId: connectionId,
  };
}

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
  requestedConnectionId?: string,
) {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
  context.mocks.api(
    googleDrivePickerContract.getSession,
    async ({ body, respond }) => {
      expect(body).toStrictEqual({
        ...(chatThreadId ? { chatThreadId } : {}),
        ...(requestedConnectionId
          ? { connectionId: requestedConnectionId }
          : {}),
      });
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

/** Drive is selectable as soon as Add opens; its preparation never disables it. */
async function findPickerItem(menu: HTMLElement) {
  const item = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  expect(item).not.toHaveAttribute("aria-disabled", "true");
  return item;
}

async function findPickerAccount(menu: HTMLElement, email: string) {
  return await waitFor(() => {
    const account = queryAllByRoleFast("menuitemradio", menu).find((item) => {
      return item.textContent?.startsWith(email);
    });
    if (!account) {
      throw new Error(`Missing account ${email}`);
    }
    return account;
  });
}

/**
 * Add prepares Drive in the background without disabling it, so a test that
 * changes the next session response first waits for that preparation's read.
 */
function sessionReads() {
  let next = context.mocks.deferred<void>();
  return {
    read() {
      if (!next.settled()) {
        next.resolve();
      }
    },
    async openAddMenu(container: ParentNode = document.body) {
      next = context.mocks.deferred<void>();
      const menu = await openAddMenu(container);
      await next.promise;
      return await findPickerItem(menu);
    },
  };
}

async function launchPicker(container: ParentNode = document.body) {
  const menu = await openAddMenu(container);
  click(await findPickerItem(menu));
}

async function openPicker() {
  await setupPage({ context, path: "/", featureSwitches });
  await launchPicker();
}

function findPicker() {
  return screen.findByRole("dialog", { name: "Google file picker" });
}

function expectSelectedLink() {
  const chip = screen
    .getByText("Planning brief")
    .closest("[data-drive-file-chip]");
  expect(chip).toHaveTextContent("PDF");
  expect(chip).toContainElement(screen.getByLabelText("Remove Planning brief"));
  expect(chip).not.toHaveTextContent(selectedLink);
  expect(screen.queryByText("Selected files")).not.toBeInTheDocument();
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
    queryFastControl("menuitem", "Upload from Google Drive", menu),
  ).not.toBeInTheDocument();
});

test("reusable Connector sessions open Picker directly with revalidated tokens on every selection", async () => {
  const sdk = installGoogleSdk(context);
  const browser = context.mocks.browser.open();
  let accessToken = "prepared-token";
  const sessions = sessionReads();
  configurePicker(() => {
    sessions.read();
    return readySession(accessToken);
  });
  await setupPage({ context, path: "/", featureSwitches });
  const firstItem = await sessions.openAddMenu();
  accessToken = "revalidated-token";
  click(firstItem);
  const firstPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["revalidated-token"]);
  click(await findFastControl("button", "Select Planning brief", firstPicker));
  await screen.findByText("Planning brief");
  expectSelectedLink();
  expect(firstPicker).not.toBeInTheDocument();
  await expect(
    screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
  ).resolves.toBeInTheDocument();

  const nextItem = await sessions.openAddMenu();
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
  expectSelectedLink();
});

test("a Picker link and a pasted Drive link render as editor chips and are sent as URLs", async () => {
  installGoogleSdk(context);
  configurePicker(readySession, RUN_THREAD_ID);
  const sent = context.mocks.deferred<string>();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    onSendRequest: (body) => {
      sent.resolve(body.prompt);
    },
  });
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  const editor = await findComposerEditor();
  await fill(editor, "Compare these references");
  await launchPicker();
  const picker = await findPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await screen.findByText("Planning brief");
  expectSelectedLink();
  expect(editor).toHaveTextContent("Compare these references");
  click(screen.getByLabelText("Remove Planning brief"));
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
  expect(editor).toHaveTextContent("Compare these references");
  await launchPicker();
  click(
    await findFastControl(
      "button",
      "Select Planning brief",
      await findPicker(),
    ),
  );
  await screen.findByText("Planning brief");

  const pastedLink = "https://docs.google.com/presentation/d/another-file/edit";
  editor.focus();
  await userEvent.setup().paste(` ${pastedLink}`);
  await expect(screen.findByText(pastedLink)).resolves.toHaveAttribute(
    "data-drive-link-chip",
  );

  click(await findFastControl("button", "Send"));
  await expect(sent.promise).resolves.toContain(selectedLink);
  await expect(sent.promise).resolves.not.toContain("Planning brief");
  await expect(sent.promise).resolves.toContain(pastedLink);
});

test("a saved Drive reference restores the filename chip and can be removed from the draft", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    return respond(
      200,
      textContinuityDraft(
        `Compare this file\n[Planning brief](<${selectedLink}> "drive:application/pdf")`,
      ),
    );
  });
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  const editor = await findComposerEditor();
  await screen.findByText("Planning brief");
  expectSelectedLink();
  click(screen.getByLabelText("Remove Planning brief"));
  expect(editor).toHaveTextContent("Compare this file");
  expect(editor).not.toHaveTextContent("Planning brief");
  expect(editor).not.toHaveTextContent(selectedLink);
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
  expectSelectedLink();
  expect(picker).not.toBeInTheDocument();
});

test.each(["cancel", "failed revalidation"] as const)(
  "a later %s preserves the selected link and leaves the composer usable",
  async (outcome) => {
    installGoogleSdk(context);
    configurePicker();
    let unavailable = false;
    const sessions = sessionReads();
    context.mocks.api(googleDrivePickerContract.getSession, ({ respond }) => {
      sessions.read();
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

    const nextItem = await sessions.openAddMenu();
    unavailable = outcome === "failed revalidation";
    click(nextItem);
    if (outcome === "cancel") {
      const picker = await findPicker();
      click(await findFastControl("button", "Cancel", picker));
    } else {
      await screen.findByText("Drive is unavailable");
    }
    expectSelectedLink();
    const editor = await findComposerEditor();
    await fill(editor, "Continue with local notes");
    expect(editor).toHaveTextContent("Continue with local notes");
    unavailable = false;
    await expect(
      findPickerItem(await openAddMenu()),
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
    findPickerItem(await openAddMenu()),
  ).resolves.toBeInTheDocument();
});

test("keyboard selection opens Picker directly and preserves the Add trigger", async () => {
  installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const add = await findFastControl("button", "Add");
  await userEvent.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  await findPickerItem(menu);
  await userEvent.keyboard("{Home}{ArrowDown}");
  await expect(
    findFastControl("menuitem", "Upload from Google Drive", menu),
  ).resolves.toHaveFocus();
  await userEvent.keyboard("{Enter}");
  const picker = await findPicker();
  click(await findFastControl("button", "Cancel", picker));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
});

test("Drive opens the last used account and lets the user switch or recover", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  let workRevoked = false;
  const overview = context.mocks.deferred<ChatConnectorOverviewEntry>();
  context.mocks.api(
    chatConnectorAccessContract.overviewTarget,
    async ({ query, respond }) => {
      expect(query).toStrictEqual(driveTarget);
      return respond(200, { connector: await overview.promise });
    },
  );
  context.mocks.api(
    googleDrivePickerContract.getSession,
    ({ body, respond }) => {
      const wanted = body.connectionId;
      if (workRevoked && wanted === connectionId) {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Account unavailable" },
        });
      }
      expect([connectionId, otherConnectionId]).toContain(wanted);
      return respond(200, {
        ...readySession(
          wanted === otherConnectionId ? "personal-token" : "work-token",
        ),
        connectionId: wanted ?? connectionId,
      });
    },
  );
  await setupPage({ context, path: "/", featureSwitches });
  await launchPicker();
  overview.resolve(
    driveAccountOverview([
      personalDrive,
      {
        ...personalDrive,
        connectionId: "a0000000-0000-4000-a000-000000000823",
        externalEmail: "denied@example.test",
        defaultEnabled: false,
        enabled: false,
      },
      currentDrive,
    ]),
  );
  const accounts = await screen.findByRole("menu", { name: "Add" });
  await findPickerAccount(accounts, "personal@example.test");
  const choices = queryAllByRoleFast("menuitemradio", accounts);
  expect(
    choices.map((choice) => {
      return choice.textContent;
    }),
  ).toStrictEqual([
    "work@example.testWork Drive",
    "personal@example.testPersonal Drive",
  ]);
  expect(choices[0]).toHaveAttribute("aria-checked", "true");
  click(await findPickerAccount(accounts, "personal@example.test"));
  const personalPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["personal-token"]);
  click(await findFastControl("button", "Cancel", personalPicker));

  await launchPicker();
  const reopened = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["personal-token", "personal-token"]);
  click(await findFastControl("button", "Cancel", reopened));

  const menu = await openAddMenu();
  await userEvent.click(
    await findFastControl("menuitem", "Switch account", menu),
  );
  const next = await screen.findByRole("menu", { name: "Add" });
  await expect(
    findPickerAccount(next, "personal@example.test"),
  ).resolves.toHaveAttribute("aria-checked", "true");
  click(await findPickerAccount(next, "work@example.test"));
  const workPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual([
    "personal-token",
    "personal-token",
    "work-token",
  ]);
  click(await findFastControl("button", "Cancel", workPicker));
  workRevoked = true;
  await launchPicker();
  const recovery = await screen.findByRole("menu", { name: "Add" });
  await findPickerAccount(recovery, "personal@example.test");
  expect(sdk.accessTokens).toHaveLength(3);
});

test("a narrow screen shows the accounts in the Add menu and can go back", async () => {
  installGoogleSdk(context);
  configurePicker(readySession, RUN_THREAD_ID);
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation("Open Google Drive on a narrow screen"),
  });
  context.mocks.browser.matchMedia((query) => {
    return query === "(max-width: 575px)";
  });
  context.mocks.api(
    chatConnectorAccessContract.overviewTarget,
    ({ respond }) => {
      return respond(200, { connector: driveAccountOverview() });
    },
  );
  await setupPage({ context, path: RUN_PATH, featureSwitches });
  await userEvent.click(await findPickerItem(await openAddMenu()));
  const accountMenu = await screen.findByRole("menu", { name: "Add" });
  const back = await findFastControl("menuitem", "Back", accountMenu);
  expect(
    queryFastControl("menuitem", "Attach", accountMenu),
  ).not.toBeInTheDocument();
  expect(queryAllByRoleFast("menuitemradio", accountMenu)).toHaveLength(2);
  await userEvent.click(back);
  await expect(findPickerItem(accountMenu)).resolves.toBeInTheDocument();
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

test("an unconnected Drive session without a Drive connector is reported by a toast", async () => {
  installGoogleSdk(context, { loaded: false });
  configurePicker(() => {
    return { kind: "connect" };
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unknown connector" },
    });
  });
  await openPicker();
  await expect(screen.findByText(DRIVE_FAILURE)).resolves.toBeInTheDocument();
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

test("a Drive account connected after the guide opens is used by the next selection without reloading", async () => {
  const sdk = installGoogleSdk(context);
  let connected = false;
  configurePicker(() => {
    return connected ? readySession() : { kind: "connect" };
  });
  configureCatalog();
  await openPicker();
  const guide = await screen.findByRole("dialog", { name: "Google Drive" });
  click(await findFastControl("button", "Close", guide));
  await waitFor(() => {
    expect(guide).not.toBeInTheDocument();
  });
  connected = true;
  await launchPicker();
  const picker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["connector-access-token"]);
  click(await findFastControl("button", "Cancel", picker));
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("a reconnect route resolved after selection uses the existing reconnect dialog instead of a blocked window", async () => {
  installGoogleSdk(context);
  const session = context.mocks.deferred<GoogleDrivePickerSession>();
  configurePicker(() => {
    return session.promise;
  });
  configureCatalog("reconnect-required");
  mockSavedConnectorAccounts(context, () => {
    return [
      connectorAccountFixture(driveTarget, {
        id: connectionId,
        displayName: "Work Drive",
      }),
    ];
  });
  mockDriveConnection();
  const browser = context.mocks.browser.open();
  await setupPage({ context, path: "/", featureSwitches });
  click(await findPickerItem(await openAddMenu()));
  session.resolve({ kind: "authorize", connectionId, authMethod: "oauth" });
  const reconnect = await screen.findByRole("dialog", { name: "Google Drive" });
  await expect(
    findFastControl("button", "Reconnect", reconnect),
  ).resolves.toBeEnabled();
  expect(browser.calls).toStrictEqual([]);
});

function mockDriveConnection() {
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
}

async function reconnectPicker(
  sessionConnectionId: string,
  selectAccount?: true,
) {
  const sdk = installGoogleSdk(context, { loaded: false });
  let authorized = false;
  configurePicker(
    () => {
      return authorized
        ? {
            ...readySession("reconnected-token"),
            connectionId: sessionConnectionId,
          }
        : { kind: "authorize", connectionId, authMethod: "oauth" };
    },
    undefined,
    selectAccount ? connectionId : undefined,
  );
  if (selectAccount) {
    context.mocks.api(
      chatConnectorAccessContract.overviewTarget,
      ({ respond }) => {
        return respond(200, {
          connector: driveAccountOverview([
            { ...currentDrive, isDefault: false },
            { ...personalDrive, isDefault: true },
          ]),
        });
      },
    );
  }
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
  mockDriveConnection();
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  // Google's SDK request starts only after the reconnect route is known.
  const apiScript = await sdk.script();
  sdk.loadApi(apiScript);
  const completeModule = await sdk.pickerModule();
  await act(() => {
    completeModule();
  });
  const pickerItem = await findPickerItem(menu);
  if (selectAccount) {
    await userEvent.click(pickerItem);
    const accountMenu = await screen.findByRole("menu", {
      name: "Add",
    });
    click(await findPickerAccount(accountMenu, "work@example.test"));
    const reconnect = await screen.findByRole("dialog", {
      name: "Google Drive",
    });
    click(await findFastControl("button", "Reconnect", reconnect));
  } else {
    click(pickerItem);
  }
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
  return { sdk, browser };
}

test("exact-account Drive reconnect starts immediately and resumes Picker for that account", async () => {
  const { sdk, browser } = await reconnectPicker(connectionId);
  const picker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["reconnected-token"]);
  click(await findFastControl("button", "Select Planning brief", picker));
  await screen.findByText("Planning brief");
  expectSelectedLink();

  // Without a reload, the next selection uses the reconnected account directly.
  await launchPicker();
  const nextPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual([
    "reconnected-token",
    "reconnected-token",
  ]);
  expect(browser.calls).toHaveLength(1);
  click(await findFastControl("button", "Cancel", nextPicker));
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("reconnecting an explicitly chosen Drive account resumes Picker for that account", async () => {
  const { sdk } = await reconnectPicker(connectionId, true);
  const picker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["reconnected-token"]);
  expect(
    screen.queryByRole("dialog", { name: "Google Drive" }),
  ).not.toBeInTheDocument();
  click(await findFastControl("button", "Cancel", picker));
});

test("a different refreshed account cannot resume the intended Drive selection", async () => {
  const { sdk } = await reconnectPicker(otherConnectionId);
  await expect(screen.findByText(DRIVE_FAILURE)).resolves.toBeInTheDocument();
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
  const sessions = sessionReads();
  configurePicker(async () => {
    sessions.read();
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
  const item = await sessions.openAddMenu(fork);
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

test("Drive stays selectable while only gapi loads and opens Picker once its module is ready", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const item = await findPickerItem(await openAddMenu());
  const apiScript = await sdk.script();
  click(item);
  sdk.loadApi(apiScript);
  const completeModule = await sdk.pickerModule();
  expect(
    screen.queryByRole("dialog", { name: "Google file picker" }),
  ).not.toBeInTheDocument();
  await act(() => {
    completeModule();
  });
  const picker = await findPicker();
  expect(sdk.scriptRequests).toStrictEqual([
    "https://apis.google.com/js/api.js",
  ]);
  expect(sdk.accessTokens).toStrictEqual(["connector-access-token"]);
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
  click(await findFastControl("button", "Cancel", picker));
  await findComposerEditor();
});

test("a Google SDK that fails while Drive is selected is reported by a toast", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const item = await findPickerItem(await openAddMenu());
  const apiScript = await sdk.script();
  click(item);
  sdk.failApi(apiScript);
  await expect(screen.findByText(DRIVE_FAILURE)).resolves.toBeInTheDocument();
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
  click(await findPickerItem(menu));
  await expect(findPicker()).resolves.toBeInTheDocument();
});

test.each(["reopening Add", "selecting Drive again"] as const)(
  "%s while the session is pending still opens one Picker",
  async (action) => {
    const sdk = installGoogleSdk(context);
    const session = context.mocks.deferred<GoogleDrivePickerSession>();
    configurePicker(() => {
      return session.promise;
    });
    await setupPage({ context, path: "/", featureSwitches });
    await launchPicker();
    if (action === "reopening Add") {
      await openAddMenu();
      await userEvent.keyboard("{Escape}");
    } else {
      await launchPicker();
    }
    session.resolve(readySession());
    const picker = await findPicker();
    expect(sdk.accessTokens).toStrictEqual(["connector-access-token"]);
    click(await findFastControl("button", "Select Planning brief", picker));
    await screen.findByText("Planning brief");
    expect(
      screen.queryByRole("dialog", { name: "Google file picker" }),
    ).not.toBeInTheDocument();
  },
);

test.each([404, 403] as const)(
  "a %s session response is reported by its toast while local Attach still accepts files",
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
    await screen.findByText("Drive session is unavailable");
    await findPickerItem(menu);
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

function configureCloud(configured: () => boolean) {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return configured()
      ? respond(200, config)
      : respond(503, {
          error: {
            code: "NOT_CONFIGURED",
            message: "Google Drive Picker is not configured",
          },
        });
  });
}

test("selecting Drive without Cloud configuration reports each failure by toast", async () => {
  installGoogleSdk(context);
  configurePicker();
  configureCloud(() => {
    return false;
  });
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  await screen.findByText("Google Drive Picker is not configured");
  click(await findPickerItem(menu));
  // The selection retries preparation, and that request reports its failure.
  await waitFor(() => {
    expect(
      screen.getAllByText("Google Drive Picker is not configured"),
    ).toHaveLength(2);
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test.each(["reopening Add", "selecting Drive"] as const)(
  "missing Cloud configuration is reported by a toast and %s retries preparation",
  async (retry) => {
    installGoogleSdk(context);
    configurePicker();
    let configured = false;
    configureCloud(() => {
      return configured;
    });
    await setupPage({ context, path: "/", featureSwitches });
    const menu = await openAddMenu();
    await screen.findByText("Google Drive Picker is not configured");
    const item = await findPickerItem(menu);
    configured = true;
    if (retry === "reopening Add") {
      await userEvent.keyboard("{Escape}");
      await launchPicker();
    } else {
      click(item);
    }
    const picker = await findPicker();
    click(await findFastControl("button", "Select Planning brief", picker));
    await expect(
      screen.findByText("Planning brief"),
    ).resolves.toBeInTheDocument();
  },
);
