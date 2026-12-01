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
const demoName = "Google Drive picker demo";

function configurePicker() {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
}

async function openComposerDemo(container: ParentNode = document.body) {
  click(await findFastControl("button", "Add", container));
  const menu = await screen.findByRole("menu", { name: "Add" });
  click(await findFastControl("menuitem", "Google Drive (demo)", menu));
  return await screen.findByRole("dialog", { name: demoName });
}

async function openDemo() {
  await setupPage({ context, path: "/", featureSwitches });
  return await openComposerDemo();
}

async function launchPicker(dialog: HTMLElement) {
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    dialog,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
  });
  click(launch);
}

async function expectUsableDemo() {
  const dialog = await screen.findByRole("dialog", { name: demoName });
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    dialog,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
    expect(launch).toHaveFocus();
  });
  return dialog;
}

test("the default-off add menu keeps local attachments without showing the demo", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.GoogleDrivePicker]: false },
  });
  click(await findFastControl("button", "Add"));
  const menu = await screen.findByRole("menu", { name: "Add" });
  await expect(
    findFastControl("menuitem", "Attach", menu),
  ).resolves.toBeInTheDocument();
  expect(
    queryFastControl("menuitem", "Google Drive (demo)", menu),
  ).not.toBeInTheDocument();
});

test("the enabled demo shows selected metadata and requests only per-file browser authorization", async () => {
  const sdk = installGoogleSdk(context);
  configurePicker();
  const dialog = await openDemo();
  expect(
    within(dialog).getByText(/does not import files into your chat/),
  ).toBeInTheDocument();
  await launchPicker(dialog);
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
  expect(
    screen.queryByRole("dialog", { name: demoName }),
  ).not.toBeInTheDocument();
  click(await findFastControl("button", "Select Planning brief", picker));
  const result = await screen.findByText("Planning brief");
  expect(result.closest("a")).toHaveAttribute(
    "href",
    "https://drive.google.com/file/d/selected-file/view",
  );
  expect(screen.getByText("application/pdf")).toBeInTheDocument();
  expect(picker).not.toBeInTheDocument();
  await expect(
    screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
  ).resolves.toBeInTheDocument();
});

test.each([
  ["cancel", []],
  ["denied", [expect.stringContaining("Could not open Google Drive")]],
] as const)(
  "asynchronous Google %s returns to an enabled, focused demo control",
  async (outcome, expectedAlerts) => {
    const sdk = installGoogleSdk(context);
    configurePicker();
    const dialog = await openDemo();
    await launchPicker(dialog);
    const authorization = await sdk.authorization;
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", { name: demoName }),
      ).not.toBeInTheDocument();
    });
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
    }
    const returned = await expectUsableDemo();
    expect(
      within(returned)
        .queryAllByRole("alert")
        .map((alert) => {
          return alert.textContent;
        }),
    ).toStrictEqual(expectedAlerts);
  },
);

test("keyboard activation hands off from the Add menu and ordinary dismissal returns to its surviving trigger", async () => {
  installGoogleSdk(context);
  configurePicker();
  await setupPage({ context, path: "/", featureSwitches });
  const add = await findFastControl("button", "Add");
  await userEvent.click(add);
  const menu = await screen.findByRole("menu", { name: "Add" });
  await userEvent.keyboard("{Home}{ArrowDown}");
  await expect(
    findFastControl("menuitem", "Google Drive (demo)", menu),
  ).resolves.toHaveFocus();
  await userEvent.keyboard("{Enter}");
  const opened = await screen.findByRole("dialog", { name: demoName });
  await waitFor(() => {
    expect(opened.contains(document.activeElement)).toBeTruthy();
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
  expect(
    screen.queryByRole("dialog", { name: demoName }),
  ).not.toBeInTheDocument();

  const dialog = await openComposerDemo();
  click(await findFastControl("button", "Close", dialog));
  await waitFor(() => {
    expect(add).toHaveFocus();
  });
  expect(
    screen.queryByRole("dialog", { name: demoName }),
  ).not.toBeInTheDocument();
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
  const dialog = await openComposerDemo(fork);
  await launchPicker(dialog);
  const authorization = await sdk.authorization;
  // Google's response remains pending while the inner demo releases its modal.
  const dismissFork = await findFastControl("button", "Close", fork);
  click(dismissFork);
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
  expect(
    screen.queryByRole("dialog", { name: demoName }),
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
  const dialog = await openComposerDemo();
  await launchPicker(dialog);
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
  expect(
    screen.queryByRole("dialog", { name: demoName }),
  ).not.toBeInTheDocument();
});

test("closing preparation releases pending scripts and ignores a late module callback before retry", async () => {
  const sdk = installGoogleSdk(context, { loaded: false });
  configurePicker();
  const first = await openDemo();
  const apiScript = await sdk.script("api");
  await expect(
    findFastControl("button", "Open Google Drive picker", first),
  ).resolves.toBeDisabled();
  click(await findFastControl("button", "Close", first));
  await findFastControl("button", "Add");
  expect(apiScript).not.toBeInTheDocument();
  sdk.loadApi(apiScript);

  const second = await openComposerDemo();
  sdk.loadIdentity(await sdk.script("identity"));
  const completeModule = await sdk.pickerModule();
  await expect(
    findFastControl("button", "Open Google Drive picker", second),
  ).resolves.toBeDisabled();
  click(await findFastControl("button", "Close", second));
  await findFastControl("button", "Add");
  await act(() => {
    completeModule();
  });
  expect(
    screen.queryByRole("dialog", { name: demoName }),
  ).not.toBeInTheDocument();
  const retried = await openComposerDemo();
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    retried,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
  });
});

test("missing Cloud configuration is reported without substituting a fake picker", async () => {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(503, {
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
  });
  const dialog = await openDemo();
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Google Picker is not configured or could not load",
  );
  await expect(
    findFastControl("button", "Try again", dialog),
  ).resolves.toBeEnabled();
});
