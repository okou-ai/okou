import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import {
  googleDrivePickerContract,
  type GoogleDrivePickerSession,
} from "@okouai/api-contracts/contracts/google-drive-picker";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse } from "msw";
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
const selectedDriveUrl =
  "https://www.googleapis.com/drive/v3/files/selected-file";
const selectedBytes = "PDF contents from Drive";
const selectedFile = Object.freeze({
  id: "30000000-0000-4000-8000-000000000821",
  filename: "Planning brief",
  contentType: "application/pdf",
  size: selectedBytes.length,
  url: "/artifacts/30000000000040008000000000000821.pdf",
});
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
  context.mocks.http.get(selectedDriveUrl, () => {
    return new HttpResponse(selectedBytes);
  });
  context.mocks.upload.success(selectedFile);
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

async function expectImportedAttachment() {
  await expect(
    findFastControl("button", "Remove Planning brief"),
  ).resolves.toBeEnabled();
  expect(screen.getByText("Planning brief").closest("a")).toBeNull();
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
  const downloaded = context.mocks.deferred<Request>();
  const stored = context.mocks.deferred<Request>();
  context.mocks.http.get(selectedDriveUrl, ({ request }) => {
    downloaded.resolve(request);
    return new HttpResponse(selectedBytes);
  });
  context.mocks.http.put(
    `https://mock-upload.r2.test/${selectedFile.id}`,
    ({ request }) => {
      stored.resolve(request);
      return new HttpResponse(null, { status: 200 });
    },
  );
  await setupPage({ context, path: "/", featureSwitches });
  const firstItem = await sessions.openAddMenu();
  accessToken = "revalidated-token";
  click(firstItem);
  const firstPicker = await findPicker();
  expect(sdk.accessTokens).toStrictEqual(["revalidated-token"]);
  click(await findFastControl("button", "Select Planning brief", firstPicker));
  await screen.findByText("Planning brief");
  await expectImportedAttachment();
  const download = await downloaded.promise;
  expect(download.headers.get("Authorization")).toBe(
    "Bearer revalidated-token",
  );
  expect(download.credentials).toBe("omit");
  expect(new URL(download.url).searchParams.get("alt")).toBe("media");
  const upload = await stored.promise;
  expect(upload.headers.has("Authorization")).toBeFalsy();
  await expect(upload.text()).resolves.toBe(selectedBytes);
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
  await expectImportedAttachment();
});

test("an in-flight Drive import can be canceled independently after reopening Picker", async () => {
  installGoogleSdk(context);
  configurePicker();
  const requested = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.http.get(selectedDriveUrl, async () => {
    requested.resolve();
    await received.promise;
    return new HttpResponse(selectedBytes);
  });
  await openPicker();
  const editor = await findComposerEditor();
  const picker = await findPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await requested.promise;
  const pending = await screen.findByRole("progressbar", {
    name: "Loading Planning brief",
  });
  expect(pending).not.toHaveAttribute("aria-valuenow");
  await fill(editor, "Keep this draft");
  await expect(findFastControl("button", "Send")).resolves.toBeDisabled();

  await launchPicker();
  const reopened = await findPicker();
  click(await findFastControl("button", "Cancel", reopened));
  expect(pending).toBeInTheDocument();
  click(await findFastControl("button", "Cancel upload Planning brief"));
  await waitFor(() => {
    expect(pending).not.toBeInTheDocument();
    expect(queryFastControl("button", "Send")).toBeEnabled();
  });
  await act(() => {
    received.resolve();
  });
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
  expect(
    screen.queryByText("Failed to upload Planning brief."),
  ).not.toBeInTheDocument();
  expect(editor).toHaveTextContent("Keep this draft");
});

test("a mixed Drive selection exports Slides and sends the ready files alongside a local attachment", async () => {
  const deck = {
    id: "google-slides",
    name: "Weekly slides",
    mimeType: "application/vnd.google-apps.presentation",
    resourceKey: "drive-resource-key",
  };
  installGoogleSdk(context, {
    files: [
      deck,
      {
        id: "unavailable",
        name: "Unavailable.pdf",
        mimeType: "application/pdf",
      },
    ],
  });
  configurePicker(readySession, RUN_THREAD_ID);
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    onSendRequest: (body) => {
      sent.resolve(body.userMessage);
    },
  });
  const localFile = new File(["local"], "Notes.txt", { type: "text/plain" });
  const contents = new Map<string, string>();
  const prepared = new Map<string, string>();
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    const id = crypto.randomUUID();
    prepared.set(id, body.filename);
    return respond(200, {
      ...body,
      id,
      url: `https://cdn.example.test/attachments/${id}`,
      uploadUrl: `https://storage.example.test/attachments/${id}`,
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(
    "https://storage.example.test/attachments/:id",
    async ({ params, request }) => {
      contents.set(prepared.get(String(params.id))!, await request.text());
      return new HttpResponse(null, { status: 200 });
    },
  );
  const exportedType =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";
  context.mocks.http.get(
    "https://www.googleapis.com/drive/v3/files/google-slides/export",
    ({ request }) => {
      expect(new URL(request.url).searchParams.get("mimeType")).toBe(
        exportedType,
      );
      expect(request.headers.get("X-Goog-Drive-Resource-Keys")).toBe(
        "google-slides/drive-resource-key",
      );
      return new HttpResponse("exported PowerPoint", {
        headers: { "content-type": exportedType },
      });
    },
  );
  context.mocks.http.get(
    "https://www.googleapis.com/drive/v3/files/unavailable",
    () => {
      return new HttpResponse(null, { status: 403 });
    },
  );

  await setupPage({ context, path: RUN_PATH, featureSwitches });
  await userEvent.upload(
    await screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
    localFile,
  );
  const local = await findFastControl("button", "Remove Notes.txt");
  await launchPicker();
  click(
    await findFastControl(
      "button",
      "Select Planning brief",
      await findPicker(),
    ),
  );
  await screen.findByText("Failed to upload Unavailable.pdf.");
  const drive = await findFastControl("button", "Remove Weekly slides.pptx");
  expect(local.parentElement?.parentElement).toBe(
    drive.parentElement?.parentElement,
  );
  expect(
    queryFastControl("button", "Remove Unavailable.pdf"),
  ).not.toBeInTheDocument();
  expect(contents.get("Weekly slides.pptx")).toBe("exported PowerPoint");
  expect(contents.get("Notes.txt")).toBe("local");
  await fill(await findComposerEditor(), "Summarize the attached files");
  const send = await findFastControl("button", "Send");
  await waitFor(() => {
    expect(send).toBeEnabled();
  });
  click(send);
  const message = await sent.promise;
  expect(message).toMatchObject({
    parts: [
      {
        type: "file",
        filenameSnapshot: "Notes.txt",
        contentType: "text/plain",
      },
      {
        type: "file",
        filenameSnapshot: "Weekly slides.pptx",
        contentType: exportedType,
      },
      { type: "text", text: "Summarize the attached files" },
    ],
  });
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
  await expectImportedAttachment();
  expect(picker).not.toBeInTheDocument();
});

test.each(["cancel", "failed revalidation"] as const)(
  "a later %s preserves an imported attachment and leaves the composer usable",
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
    await expectImportedAttachment();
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

async function reconnectPicker(sessionConnectionId: string) {
  const sdk = installGoogleSdk(context, { loaded: false });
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
  click(await findPickerItem(menu));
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
  await expectImportedAttachment();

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
