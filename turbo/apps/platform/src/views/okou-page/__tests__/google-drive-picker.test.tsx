import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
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

async function launchPicker() {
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
  return await screen.findByRole("dialog", { name: "Google file picker" });
}

test("the default-off Add menu keeps local Attach without a Drive entry", async () => {
  await setupPage({ context, path: "/" });
  const menu = await openAddMenu();
  await expect(
    findFastControl("menuitem", "Attach", menu),
  ).resolves.toBeInTheDocument();
  expect(
    queryFastControl("menuitem", "Upload from Google Drive", menu),
  ).toBeNull();
});

test("directly pasted Drive URLs keep their text chip without authorizing Picker", async () => {
  const sdk = installGoogleSdk(context);
  await setupPage({ context, path: "/", featureSwitches });
  const editor = await findComposerEditor();
  const url = "https://docs.google.com/presentation/d/reference/edit";
  const user = userEvent.setup();
  await user.click(editor);
  await user.paste(url);
  await expect(screen.findByText(url)).resolves.toHaveAttribute(
    "data-drive-link-chip",
  );
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("a missing Picker configuration shows its API toast without opening authorization", async () => {
  const sdk = installGoogleSdk(context);
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(503, {
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
  });
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  await expect(
    screen.findByText("Google Drive Picker is not configured"),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("menuitem", "Upload from Google Drive", menu),
  ).resolves.toBeInTheDocument();
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("a blocked Google SDK reports a toast when Drive is selected", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  const script = await sdk.script();
  const item = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  await act(() => {
    sdk.failApi(script);
  });
  await waitFor(() => {
    expect(item).not.toHaveAttribute("aria-disabled", "true");
  });
  click(item);
  await expect(
    screen.findByText(/^Could not open Google Drive/),
  ).resolves.toBeInTheDocument();
  expect(sdk.initTokenClient).not.toHaveBeenCalled();
});

test("after preparation, keyboard selection opens Drive and cancel returns focus to Add", async () => {
  installGoogleSdk(context);
  const configuration = context.mocks.deferred<typeof config>();
  context.mocks.api(
    googleDrivePickerContract.getConfig,
    async ({ respond }) => {
      return respond(200, await configuration.promise);
    },
  );
  await setupPage({ context, path: "/", featureSwitches });
  const add = await findFastControl("button", "Add");
  const user = userEvent.setup();
  await user.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  const item = await findFastControl(
    "menuitem",
    "Upload from Google Drive",
    menu,
  );
  expect(item).toHaveAttribute("aria-disabled", "true");

  await act(() => {
    configuration.resolve(config);
  });
  await waitFor(() => {
    expect(item).not.toHaveAttribute("aria-disabled", "true");
  });
  await user.keyboard("{Home}{ArrowDown}");
  expect(item).toHaveFocus();
  await user.keyboard("{Enter}");
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Cancel", picker));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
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
  await setupPage({ context, path: RUN_PATH, featureSwitches });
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
  await setupPage({ context, path: "/", featureSwitches });
  const picker = await launchPicker();
  click(await findFastControl("button", "Cancel", picker));
  expect(picker).not.toBeInTheDocument();
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("leaving the composer closes Google Picker and ignores a late selection", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/workflows", featureSwitches });
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("link", /^New chat/));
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
  await setupPage({ context, path: "/", featureSwitches });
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
    screen.queryByText("Failed to upload Planning brief."),
  ).not.toBeInTheDocument();
});

test("an inaccessible Drive selection reports the shared attachment failure", async () => {
  installGoogleSdk(context);
  configurePicker();
  context.mocks.http.get(selectedDriveUrl, () => {
    return new HttpResponse(null, { status: 403 });
  });
  await setupPage({ context, path: "/", featureSwitches });
  const picker = await launchPicker();
  click(await findFastControl("button", "Select Planning brief", picker));
  await expect(
    screen.findByText("Failed to upload Planning brief."),
  ).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Remove Planning brief")).toBeNull();
});
