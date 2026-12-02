import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
  selectPassage,
} from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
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

function configurePicker() {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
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

test("choosing Google Drive directly authorizes the official picker and displays selected metadata", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await openPicker();
  const authorization = await sdk.authorization;
  expect(authorization).toMatchObject({
    scope: "https://www.googleapis.com/auth/drive.file",
    includeGrantedScopes: false,
  });
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Select Planning brief", picker));
  const result = await screen.findByText("Planning brief");
  expect(result.closest("a")).toHaveAttribute(
    "href",
    "https://drive.google.com/file/d/selected-file/view",
  );
  expect(screen.getByText("application/pdf")).toBeInTheDocument();
  expect(
    screen.getByText(/does not import files into your chat/),
  ).toBeInTheDocument();
  expect(picker).not.toBeInTheDocument();
  await expect(
    screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
  ).resolves.toBeInTheDocument();
});

test.each(["cancel", "denied"] as const)(
  "a later %s preserves the last successful Google selection",
  async (outcome) => {
    const sdk = installGoogleSdk(context);
    configurePicker();
    await openPicker();
    const first = await sdk.authorization;
    await act(() => {
      first.grant();
    });
    const initialPicker = await screen.findByRole("dialog", {
      name: "Google file picker",
    });
    click(
      await findFastControl("button", "Select Planning brief", initialPicker),
    );
    await screen.findByText("Planning brief");

    const next = sdk.nextAuthorization();
    await launchPicker();
    const authorization = await next;
    await act(() => {
      if (outcome === "denied") {
        authorization.deny();
      } else {
        authorization.grant();
      }
    });
    if (outcome === "cancel") {
      const picker = await screen.findByRole("dialog", {
        name: "Google file picker",
      });
      click(await findFastControl("button", "Cancel", picker));
    } else {
      await screen.findByRole("alert");
    }
    expect(screen.getByText("Planning brief").closest("a")).toHaveAttribute(
      "href",
      "https://drive.google.com/file/d/selected-file/view",
    );
    expect(screen.getByText("application/pdf")).toBeInTheDocument();
  },
);

test("cancelling Google selection returns to a usable composer and Add menu", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await openPicker();
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Cancel", picker));
  const editor = await findComposerEditor();
  await fill(editor, "Continue with local notes");
  expect(editor).toHaveTextContent("Continue with local notes");
  await expect(
    findReadyPickerItem(await openAddMenu()),
  ).resolves.toBeInTheDocument();
});

test("denied Google authorization is reported in the composer without blocking its controls", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await openPicker();
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.deny();
  });
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Could not open Google Drive",
  );
  const editor = await findComposerEditor();
  await fill(editor, "Continue without Google Drive");
  expect(editor).toHaveTextContent("Continue without Google Drive");
  await expect(
    findReadyPickerItem(await openAddMenu()),
  ).resolves.toBeInTheDocument();
});

test("keyboard selection launches Google authorization directly and preserves the Add trigger", async () => {
  const sdk = installGoogleSdk(context);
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
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Cancel", picker));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
});

test("dismissing a Fork composer cancels its pending OAuth before a late Google response", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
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
  await launchPicker(fork);
  const authorization = await sdk.authorization;
  click(await findFastControl("button", "Close", fork));
  await findFastControl("button", "Add");
  expect(fork).not.toBeInTheDocument();
  expect(location.pathname).toBe(RUN_PATH);
  await act(() => {
    authorization.grant();
  });
  expect(original).toHaveTextContent("Keep the source notes");
  await fill(original, "Keep the source notes and continue here");
  expect(original).toHaveTextContent("Keep the source notes and continue here");
  expect(original).toHaveFocus();
  expect(
    screen.queryByRole("dialog", { name: "Google file picker" }),
  ).not.toBeInTheDocument();
  expect(screen.queryByText("Planning brief")).not.toBeInTheDocument();
});

test("browser navigation disposes a pending Picker and ignores its late selection", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/workflows", featureSwitches });
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", /^New chat/));
  await findComposerEditor();
  await launchPicker();
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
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

test("the Add menu prepares cold Google SDKs before enabling direct selection", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const menu = await openAddMenu();
  const item = await findFastControl("menuitem", "Google Drive (demo)", menu);
  const apiScript = await sdk.script("api");
  expect(item).toHaveAttribute("aria-disabled", "true");
  sdk.loadApi(apiScript);
  sdk.loadIdentity(await sdk.script("identity"));
  const completeModule = await sdk.pickerModule();
  expect(item).toHaveAttribute("aria-disabled", "true");
  await act(() => {
    completeModule();
  });
  click(await findReadyPickerItem(menu));
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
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
  const apiScript = await sdk.script("api");
  window.history.back();
  await screen.findByRole("heading", { name: "Workflows" });
  expect(apiScript).not.toBeInTheDocument();
  sdk.loadApi(apiScript);
  click(await findFastControl("link", /^New chat/));
  await findComposerEditor();
  const menu = await openAddMenu();
  sdk.loadIdentity(await sdk.script("identity"));
  const completeModule = await sdk.pickerModule();
  await act(() => {
    completeModule();
  });
  await expect(findReadyPickerItem(menu)).resolves.toBeInTheDocument();
});

test("missing Cloud configuration is reported inline and reopening Add retries preparation", async () => {
  const sdk = installGoogleSdk(context);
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
  const authorization = await sdk.authorization;
  await act(() => {
    authorization.grant();
  });
  const picker = await screen.findByRole("dialog", {
    name: "Google file picker",
  });
  click(await findFastControl("button", "Select Planning brief", picker));
  await expect(
    screen.findByText("Planning brief"),
  ).resolves.toBeInTheDocument();
});
