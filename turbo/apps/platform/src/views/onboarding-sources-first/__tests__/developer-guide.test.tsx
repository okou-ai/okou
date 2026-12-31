// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import {
  computerUseHostsContract,
  computerUseHostSchema,
} from "@okouai/api-contracts/contracts/computer-use";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  mockOnboardingConnectorCatalog,
  onboardingOAuth,
  onboardingSourceItem,
} from "./onboarding-catalog-test-helpers.ts";

const context = testContext();
async function start(path = "/onboarding?flow=developer") {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({
    context,
    path,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.DeveloperTaskOnboarding]: true },
  });
}
function computer() {
  const id = crypto.randomUUID();
  const displayName = "Studio Mac";
  let online = false;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id,
              kind: "desktop",
              displayName,
              lastSeenAt: null,
              supportsTerminal: true,
              supportsAgent: true,
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(computerUseHostsContract.get, ({ respond }) => {
    const lastSeenAt = "2026-11-03T16:30:00Z";
    return respond(
      200,
      computerUseHostSchema.parse({
        id,
        displayName,
        status: online ? "online" : "offline",
        lastSeenAt,
        createdAt: lastSeenAt,
        appVersion: "1.10.0",
        osVersion: "macOS 15",
        supportedCapabilities: [],
        permissions: { accessibility: true, screenRecording: true },
      }),
    );
  });
  return () => {
    online = true;
  };
}

test("the web role choice keeps Work on standard onboarding", async () => {
  await start("/onboarding");
  await expect(findAction("button", "Continue")).resolves.toBeDisabled();
  click(await screen.findByText("Work"));
  click(await findAction("button", "Continue"));
  await expect(
    screen.findByRole("heading", { name: "What kind of work do you do?" }),
  ).resolves.toBeInTheDocument();
});

test("developers copy the selected client's setup and choose a real computer after it reconnects", async () => {
  const wake = computer();
  const clipboard = context.mocks.browser.clipboardWriteText();
  await start("/onboarding");
  click(await screen.findByText("Developer"));
  click(await findAction("button", "Continue"));
  click(await screen.findByText("Control another computer"));
  click(await findAction("tab", "Claude Code"));
  await screen.findByText(
    "claude mcp add --transport http okou https://okou.ai/mcp",
  );
  click(await findAction("button", "Copy command"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "claude mcp add --transport http okou https://okou.ai/mcp",
    ]);
  });
  click(await findAction("button", "Continue"));
  await screen.findByText(/Offline. Wake the computer/);
  expect(screen.getByText("Studio Mac").closest("button")).toBeDisabled();
  wake();
  click(await findAction("button", "Refresh"));
  await screen.findByText("Online");
  click(screen.getByText("Studio Mac"));
  await screen.findByRole("heading", { name: "Back to Claude Code" });
  click(await findAction("button", "Switch device"));
  await screen.findByText("Connect the other computer");
  click(await screen.findByText("Studio Mac"));
  await screen.findByRole("heading", { name: "Back to Claude Code" });
  click(await findAction("button", "Copy prompt"));
  await waitFor(() => {
    expect(clipboard.writes.at(-1)).toContain("Studio Mac");
  });
  expect(location.search).not.toContain("Studio");
  click(await findAction("tab", "Disk space"));
  await screen.findByText(/free disk space/);
  click(await findAction("button", "Preview Claude Code response"));
  await screen.findByText(/186 GiB/);
  expect(clipboard.writes).toHaveLength(2);
  click(await findAction("button", "Try another task"));
  await screen.findByText(/free disk space/);
  click(await findAction("button", "Finish"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("phone setup skips MCP and opens the phone instructions without granting control", async () => {
  const wake = computer();
  wake();
  await start();
  click(await screen.findByText("Check my agents from my phone"));
  await screen.findByText("Online");
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  click(screen.getByText("Studio Mac"));
  expect(
    screen.queryByText("https://app.okou.ai/computers"),
  ).not.toBeInTheDocument();
  click(await findAction("button", "Back"));
  click(await screen.findByText("Studio Mac"));
  click(await findAction("button", "Switch device"));
  await screen.findByText("Connect your computer");
  click(await screen.findByText("Studio Mac"));
  click(await findAction("button", "Finish and show QR code"));
  await expect(
    screen.findByText("https://app.okou.ai/computers"),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Switch device")).not.toBeInTheDocument();
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("Cursor can use an authorized app without a computer or a plan", async () => {
  mockOnboardingConnectorCatalog(context, [
    onboardingSourceItem({
      slug: "github",
      label: "GitHub",
      description: "Review changes",
      hasAccount: true,
    }),
    onboardingSourceItem({
      slug: "slack",
      label: "Slack",
      description: "Discuss changes",
      hasAccount: false,
    }),
  ]);
  await start();
  click(await screen.findByText("Use my apps in a coding agent"));
  click(await findAction("tab", "Cursor"));
  await screen.findByText(/mcpServers/);
  click(await findAction("button", "Continue"));
  await expect(findAction("tab", "Cursor")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  click(await findAction("tab", "Codex"));
  click(await findAction("tab", "Cursor"));
  click(await screen.findByText("Slack"));
  await findAction("button", "Connect Slack");
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  click(await findAction("button", "Back"));
  click(await screen.findByText("GitHub"));
  await screen.findByRole("heading", { name: "Back to Cursor" });
  await screen.findByText(/GitHub pull requests awaiting my review/);
  click(await findAction("tab", "Failed checks"));
  await screen.findByText(/latest failed check/);
  click(await findAction("button", "Preview Cursor response"));
  await screen.findByText(/The mobile layout check failed/);
  click(await findAction("button", "Back"));
  click(await findAction("button", "Change app"));
  await screen.findByText("Slack");
  expect(queryAction("link", "Download for macOS")).not.toBeInTheDocument();
});

test("returning to the role picker leaves Work available", async () => {
  await start();
  await screen.findByText("What would you like to do first?");
  click(await findAction("button", "Back"));
  await expect(screen.findByText("Work")).resolves.toBeInTheDocument();
});
test("an empty directory offers setup and a way to finish later without claiming a connection", async () => {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [] });
  });
  await start(
    "/onboarding/experience?flow=developer&devGoal=remote&devStage=target",
  );
  await screen.findByText("Connect the other computer");
  await expect(findAction("tab", "Codex")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  click(await findAction("tab", "Linux"));
  await screen.findByText("curl -fsSL https://node.okou.ai | sh");
  click(await findAction("tab", "Cursor"));
  await waitFor(() => {
    expect(queryAction("tab", "Cursor")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(queryAction("tab", "Linux")).toHaveAttribute("aria-selected", "true");
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  click(
    await screen.findByText("Only one computer? Check agents from your phone"),
  );
  await screen.findByText("Connect your computer");
  click(await findAction("button", "Set up later"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("a saved plan still resumes computer setup when the task switch is enabled", async () => {
  mockOnboardingDraft(context, {
    step: "ready",
    answers: {
      flow: "developer",
      industry: null,
      experienced: false,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await start("/onboarding");
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(location.pathname).toBe("/onboarding/ready");
  expect(
    screen.queryByText("What would you like to do first?"),
  ).not.toBeInTheDocument();
});

test("the app prompt uses the client picked during permissions after OAuth completes", async () => {
  const auth = onboardingOAuth(context, "github", "GitHub");
  await start(
    "/onboarding/experience?flow=developer&devGoal=apps&devTool=codex&devStage=target",
  );
  click(await screen.findByText("GitHub"));
  await findAction("button", "Connect GitHub");
  click(await findAction("tab", "Claude Code"));
  click(await findAction("button", "Connect GitHub"));
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(auth.url);
  });
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  auth.authorize();
  await screen.findByRole("heading", { name: "Back to Claude Code" });
  await expect(findAction("button", "Copy prompt")).resolves.toBeEnabled();
});

test("pairing an example only previews the selected client's task and leaves the real device list intact", async () => {
  const wake = computer();
  wake();
  await start(
    "/onboarding/experience?flow=developer&devGoal=remote&devStage=target",
  );
  await screen.findByText("Online");
  click(await findAction("tab", "Claude Code"));
  click(await screen.findByText("Add another computer"));
  click(await findAction("tab", "Linux"));
  click(await findAction("button", "Simulate pairing"));
  await screen.findByRole("dialog", { name: "Link Build server?" });
  click(await findAction("button", "Cancel"));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  click(await findAction("button", "Simulate pairing"));
  click(await findAction("button", "Link computer"));
  await screen.findByText(/whether Build server is online/);
  click(await findAction("button", "Preview Claude Code response"));
  await screen.findByText(
    "Claude Code is waiting for your approval to run the tests.",
  );
  click(await findAction("button", "Try another task"));
  click(await findAction("tab", "Disk space"));
  click(await findAction("button", "Preview Claude Code response"));
  await screen.findByText(/186 GiB/);
  click(await findAction("button", "End demo"));
  await screen.findByText("Studio Mac");
  expect(screen.queryByText(/Build server/)).not.toBeInTheDocument();
  expect(queryAction("tab", "Claude Code")).toHaveAttribute(
    "aria-selected",
    "true",
  );
  click(
    await screen.findByText("Only one computer? Check agents from your phone"),
  );
  await screen.findByText("Connect your computer");
  expect(queryAction("tab", "Claude Code")).not.toBeInTheDocument();
});

test("the phone pairing demo previews sample sessions without completing setup", async () => {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [] });
  });
  await start(
    "/onboarding/experience?flow=developer&devGoal=phone&devStage=target",
  );
  click(await findAction("button", "Simulate pairing"));
  await screen.findByRole("dialog", { name: "Link MacBook Pro?" });
  click(await findAction("button", "Link computer"));
  click(await findAction("button", "Preview on phone"));
  await screen.findByText("Needs input");
  await screen.findByText("Working");
  expect(
    screen.queryByText("https://app.okou.ai/computers"),
  ).not.toBeInTheDocument();
  click(await findAction("button", "End demo"));
  await screen.findByText("Connect your computer");
  expect(screen.queryByText("MacBook Pro")).not.toBeInTheDocument();
});
