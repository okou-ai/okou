// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import {
  computerUseHostsContract,
  computerUseHostSchema,
} from "@okouai/api-contracts/contracts/computer-use";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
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

async function start(
  path = "/onboarding?flow=builder",
  tier: "limited-free-1" | "pro" = "pro",
  runtime = context,
) {
  runtime.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  runtime.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      tier,
      ...billingPlanCapabilities(tier),
    });
  });
  await setupPage({
    context: runtime,
    path,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.DeveloperTaskOnboarding]: true },
  });
}

/** A computer or app above the prompt, found by its name. */
async function findPick(name: string) {
  return await waitFor(() => {
    const pick = queryAllByRoleFast("button").find((button) => {
      return (
        button.hasAttribute("aria-pressed") &&
        button.textContent?.includes(name)
      );
    });
    if (!pick) {
      throw new Error(`Expected ${name} among the choices`);
    }
    return pick;
  });
}

const clientId = "test-user-123";

function mockComputers(
  names: Readonly<Record<string, "online" | "offline">>,
  runtime = context,
  presetIds?: Readonly<Record<string, string>>,
) {
  const rows = Object.entries(names).map(([displayName, status]) => {
    const id = presetIds?.[displayName] ?? crypto.randomUUID();
    const channelName = `computer-use-host:${clientId}:org:${id}:first`;
    runtime.mocks.ably.setPresenceMembers(
      channelName,
      status === "online" ? [clientId] : [],
    );
    return { id, displayName, status, presence: { channelName, clientId } };
  });
  mockDeviceDirectory(runtime, () => {
    return {
      devices: rows.map(({ id, displayName, presence }) => {
        return {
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
              presence,
              supportsTerminal: true,
              supportsAgent: true,
            },
          ],
        };
      }),
    };
  });
  runtime.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    const row = rows.find((item) => {
      return item.id === params.hostId;
    });
    const lastSeenAt = "2026-11-03T16:30:00Z";
    return respond(
      200,
      computerUseHostSchema.parse({
        id: params.hostId,
        displayName: row?.displayName,
        status: row?.status,
        lastSeenAt,
        createdAt: lastSeenAt,
        appVersion: "1.10.0",
        osVersion: "macOS 15",
        supportedCapabilities: [],
        permissions: { accessibility: true, screenRecording: true },
      }),
    );
  });
  return rows;
}

test("the web role choice distinguishes coding vs non-coding and keeps Work on standard onboarding", async () => {
  await start("/onboarding");
  await expect(findAction("button", "Continue")).resolves.toBeDisabled();
  expect(
    screen.getByText("Most of my AI work doesn’t involve writing code."),
  ).toBeInTheDocument();
  expect(
    screen.getByText("My everyday AI work includes having AI write code."),
  ).toBeInTheDocument();
  click(await screen.findByText("Work"));
  expect(new URLSearchParams(location.search).get("devRole")).toBe(
    "source_first",
  );
  click(await findAction("button", "Continue"));
  await expect(
    screen.findByRole("heading", { name: "What do you mainly do?" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/onboarding/sources");
});

function mockWorkTools() {
  mockOnboardingConnectorCatalog(
    context,
    (
      [
        ["notion", "Notion", true],
        ["google-drive", "Google Drive", false],
        ["hubspot", "HubSpot", false],
      ] as const
    ).map(([slug, label, hasAccount]) => {
      return onboardingSourceItem({
        slug,
        label,
        description: label,
        hasAccount,
      });
    }),
  );
}

test("Work picks an industry and its tools on one page, and Back returns to the role choice", async () => {
  mockWorkTools();
  await start("/onboarding?flow=source_first");
  await screen.findByText("Choose your work to see the tools that fit");
  await expect(findAction("button", "Skip")).resolves.toBeDisabled();
  await expect(findAction("button", "Continue")).resolves.toBeDisabled();
  expect(queryAction("button", "Software & apps")).toBeNull();

  click(await findPick("Design & creative"));
  await expect(
    findAction("button", "Connect Google Drive"),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Connect HubSpot")).toBeNull();
  await expect(findAction("button", "Skip")).resolves.toBeEnabled();
  await waitFor(async () => {
    await expect(findAction("button", "Continue")).resolves.toBeEnabled();
  });

  // Another industry brings its own tools and keeps the connected one.
  click(await findPick("Sales & customer development"));
  await expect(
    findAction("button", "Connect HubSpot"),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Connect Google Drive")).toBeNull();
  await expect(
    findAction("button", "Manage Notion access"),
  ).resolves.toBeInTheDocument();

  click(await findAction("button", "Back"));
  await expect(
    screen.findByRole("heading", { name: "How will you use Okou?" }),
  ).resolves.toBeInTheDocument();
});

test("progress saved on the earlier industry step resumes on the combined page", async () => {
  mockWorkTools();
  mockOnboardingDraft(context, {
    step: "industry",
    answers: {
      flow: "source_first",
      industry: "design",
      experienced: null,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await start("/onboarding");
  await expect(
    findAction("button", "Connect Google Drive"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/onboarding/sources");
  await expect(findPick("Design & creative")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("reloading the role choice after Back from Work keeps the choice open", async () => {
  mockOnboardingDraft(context, {
    step: "sources",
    answers: {
      flow: "source_first",
      industry: "design",
      experienced: null,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await start("/onboarding?flow=choose");
  await expect(
    screen.findByRole("heading", { name: "How will you use Okou?" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/onboarding");
});

test("Builder opens the theme step first for paid workspaces and Back returns to the role choice", async () => {
  await start("/onboarding");
  click(await screen.findByText("Builder"));
  expect(new URLSearchParams(location.search).get("devRole")).toBe("builder");
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Choose your workspace theme" });
  expect(new URLSearchParams(location.search).get("flow")).toBe("builder");
  click(await findAction("button", "Back"));
  await expect(screen.findByText("Work")).resolves.toBeInTheDocument();
});

test("a free member claims the cloud computer with Antigravity, customizes theme live, and sees every task at once", async () => {
  await start("/onboarding?flow=developer", "limited-free-1");
  await screen.findByRole("heading", {
    name: "Claim your free cloud computer",
  });
  await screen.findByText("Antigravity");
  expect(screen.queryByText("Gemini")).not.toBeInTheDocument();
  expect(queryAction("button", "Next")).not.toBeInTheDocument();
  expect(queryAction("button", "Skip")).not.toBeInTheDocument();
  click(await screen.findByText("Use Okou’s model on your cloud computer"));
  await screen.findByRole("heading", { name: "Choose your workspace theme" });
  click(await findAction("button", "Dark"));
  await waitFor(() => {
    expect(document.documentElement.dataset.theme).toBe("dark");
  });
  click(await findAction("button", "Golden hour"));
  await waitFor(() => {
    expect(document.documentElement.dataset.colorTheme).toBe("golden-hour");
  });
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", {
    name: "What would you like to do first?",
  });
  expect(screen.getByText("Control a computer myself")).toBeInTheDocument();
  expect(
    screen.getByText("Let my coding agent control a computer"),
  ).toBeInTheDocument();
  expect(screen.getByText("Use my apps in a coding agent")).toBeInTheDocument();
  expect(screen.queryByText("Check on my agents")).not.toBeInTheDocument();
  click(await findAction("button", "Skip"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("a coding agent gets a prompt for the only online computer and survives a full reload via URL params", async () => {
  const rows = mockComputers({
    "Studio Mac": "online",
    "Old laptop": "offline",
  });
  const clipboard = context.mocks.browser.clipboardWriteText();
  await start();
  await screen.findByRole("heading", { name: "Choose your workspace theme" });
  click(await findAction("button", "Continue"));
  click(await screen.findByText("Let my coding agent control a computer"));
  click(await findAction("tab", "Claude Code"));
  click(await findAction("button", "Copy command"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "claude mcp add --transport http okou https://okou.ai/mcp",
    ]);
  });
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Try a task from Claude Code" });
  // The computer and its prompt share the last step.
  for (const bar of screen.getAllByRole("progressbar")) {
    expect(bar).toHaveAttribute("aria-valuenow", "5");
    expect(bar).toHaveAttribute("aria-valuemax", "5");
  }
  await expect(findPick("Old laptop")).resolves.toBeDisabled();
  await findAction("button", "Copy prompt");
  await expect(findPick("Studio Mac")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Copy prompt"));
  await screen.findByText("Now paste it into Claude Code.");
  expect(clipboard.writes.at(-1)).toContain("Studio Mac");
  expect(location.search).not.toContain("Studio");
  await expect(findAction("button", "Open this device")).resolves.toBeEnabled();

  // Reloading preserves the selected computer, prompt step, and copied state.
  const reloadedUrl = location.pathname + location.search;
  cleanup();
  const nextRuntime = createTestRuntime(context);
  mockComputers(
    { "Studio Mac": "online", "Old laptop": "offline" },
    nextRuntime,
    { "Studio Mac": rows[0]!.id, "Old laptop": rows[1]!.id },
  );
  await start(reloadedUrl, "pro", nextRuntime);
  await screen.findByRole("heading", { name: "Try a task from Claude Code" });
  await expect(findAction("button", "Open this device")).resolves.toBeEnabled();

  click(await findAction("tab", "Latest build"));
  await screen.findByText(/passed in 38 seconds/);
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
});

test("choosing another computer swaps the prompt and asks for a new copy", async () => {
  mockComputers({ "Studio Mac": "online", "Build server": "online" });
  context.mocks.browser.clipboardWriteText();
  await start(
    "/onboarding/experience?flow=builder&devGoal=remote&devMode=agent&devStage=device",
  );
  await screen.findByText("Choose a computer to get a prompt.");
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  click(await findPick("Studio Mac"));
  await screen.findByText(/free on Studio Mac/);
  click(await findAction("button", "Copy prompt"));
  await screen.findByText(/^Now paste it into/);
  await expect(findAction("button", "Open this device")).resolves.toBeEnabled();
  click(await findPick("Build server"));
  await screen.findByText(/free on Build server/);
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
});

test("setup waits only after the command is copied, survives reload, and Back returns to the computers", async () => {
  const rows = mockComputers({ "Studio Mac": "offline" });
  context.mocks.browser.clipboardWriteText();
  await start(
    "/onboarding/experience?flow=builder&devGoal=remote&devMode=self&devStage=device",
  );
  await screen.findByText("Offline. Wake the computer and reopen Okou.");
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Add computer"));
  await screen.findByRole("heading", { name: "Connect another computer" });
  click(await findAction("tab", "Linux"));
  await screen.findByText("curl -fsSL https://node.okou.ai | sh");
  expect(screen.queryByText(/Waiting for your computer/)).toBeNull();
  click(await findAction("button", "Copy command"));
  await screen.findByText(/Waiting for your computer/);

  const reloadedUrl = location.pathname + location.search;
  cleanup();
  const nextRuntime = createTestRuntime(context);
  mockComputers({ "Studio Mac": "offline" }, nextRuntime, {
    "Studio Mac": rows[0]!.id,
  });
  await start(reloadedUrl, "pro", nextRuntime);
  await screen.findByText(/Waiting for your computer/);

  click(await findAction("button", "Back"));
  await expect(screen.findByText("Studio Mac")).resolves.toBeInTheDocument();
});

test("opening a computer finishes setup with that computer beside the chat", async () => {
  const id = mockComputers({ "Studio Mac": "online" })[0]!.id;
  await start(
    "/onboarding/experience?flow=builder&devGoal=remote&devMode=self&devStage=device",
  );
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /Studio Mac/ })).toBeChecked();
  });
  await screen.findByRole("heading", { name: "Studio Mac is ready" });
  // Opening it yourself ends here: role, theme, task and computer.
  for (const bar of screen.getAllByRole("progressbar")) {
    expect(bar).toHaveAttribute("aria-valuenow", "4");
    expect(bar).toHaveAttribute("aria-valuemax", "4");
  }
  await expect(
    findAction("button", "Add computer"),
  ).resolves.toBeInTheDocument();
  click(await findAction("button", "Open this device"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  const params = new URLSearchParams(location.search);
  expect(params.get("pnl_type")).toBe("node");
  expect(params.get("pnl_deviceId")).toBe(id);
});

test("a connected app shows its prompt below the apps", async () => {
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
  context.mocks.browser.clipboardWriteText();
  await start();
  click(await findAction("button", "Continue"));
  click(await screen.findByText("Use my apps in a coding agent"));
  click(await findAction("tab", "Cursor"));
  await screen.findByText(/mcpServers/);
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Try your apps in Cursor" });
  await screen.findByText("Choose an app to get its prompt.");
  await expect(findPick("Slack")).resolves.toHaveTextContent("Connect");
  click(await findPick("GitHub"));
  click(await findAction("tab", "Failed checks"));
  await screen.findByText(/most recent failed check/);
  click(await findAction("button", "Copy prompt"));
  await screen.findByText(/Now paste it into Cursor/);
  click(await findAction("button", "Open Okou"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("an app shows its prompt once authorization completes", async () => {
  const auth = onboardingOAuth(context, "github", "GitHub");
  await start(
    "/onboarding/experience?flow=builder&devGoal=apps&devTool=claude&devStage=apps",
  );
  click(await findPick("GitHub"));
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(auth.url);
  });
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  auth.authorize();
  await findAction("button", "Copy prompt");
  await expect(findPick("GitHub")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("an app step without an app task falls back to the computers", async () => {
  mockComputers({ "Studio Mac": "online" });
  await start(
    "/onboarding/experience?flow=builder&devGoal=remote&devMode=self&devStage=apps",
  );
  await expect(
    screen.findByRole("heading", { name: "Studio Mac is ready" }),
  ).resolves.toBeInTheDocument();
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
