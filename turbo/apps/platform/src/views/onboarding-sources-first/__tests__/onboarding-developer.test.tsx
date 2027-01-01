// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import {
  remoteDevicesContract,
  type RemoteDeviceConnectionKind,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "../../okou-page/__tests__/chat-composer-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  desktop,
  macComputer,
} from "../../okou-page/__tests__/desktop-chat-test-helpers.ts";
import {
  personalAccount,
  serveClaudeLogin,
  serveCodexLogin,
} from "../../okou-page/__tests__/personal-account-settings-fixtures.ts";

const context = testContext();
const path = "/onboarding?flow=developer";

function newcomer() {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
}

const developerTitle = "How would you like to start with Okou?";
const planNotice =
  "Tasks run on this plan count toward its usage limits and don’t use Okou credits.";

test.each(["Codex", "Claude Code"])(
  "developer onboarding explains plan usage only after Connect %s",
  async (provider) => {
    newcomer();
    context.mocks.data.personalModelProviders([]);
    if (provider === "Codex") {
      serveCodexLogin(context);
    } else {
      serveClaudeLogin(context);
    }
    await setupPage({ context, path });
    await screen.findByRole("heading", { name: developerTitle });
    expect(
      screen.getByText(
        "Start with Okou right away, or connect a Codex or Claude Code plan you already have.",
      ),
    ).toBeVisible();
    expect(screen.queryByText(planNotice)).not.toBeInTheDocument();
    click(screen.getByText(provider));
    const connect = await findAction("button", "Connect " + provider);
    expect(screen.queryByText(planNotice)).not.toBeInTheDocument();
    click(connect);
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(planNotice)).toBeVisible();
    expect(dialog).toHaveAccessibleDescription(planNotice);
  },
);

test("retrying an unconfirmed Codex approval checks the account without starting another sign-in", async () => {
  newcomer();
  serveCodexLogin(context);
  const approval = context.mocks.deferred<void>();
  const account = personalAccount("ChatGPT");
  context.mocks.api(codexDeviceAuthContract.complete, async ({ respond }) => {
    await approval.promise;
    return respond(200, {
      status: "complete",
      created: true,
      provider: account,
    });
  });
  await setupPage({ context, path });
  click(await screen.findByText("Codex"));
  const connect = await findAction("button", "Connect Codex");
  await waitFor(() => {
    expect(connect).toBeEnabled();
  });
  click(connect);
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("PLAN-8261");
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Accounts unavailable" },
    });
  });
  approval.resolve();
  await screen.findByText(/couldn’t check your Codex connection/u);
  expect(dialog).not.toBeInTheDocument();
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    return respond(200, { subscriptions: [account] });
  });
  click(await findAction("button", "Check again"));
  await expect(findAction("button", "Connected")).resolves.toBeDisabled();
  expect(screen.queryByRole("dialog")).toBeNull();
});

test("developer onboarding enables a Codex retry only after cancellation and account confirmation", async () => {
  newcomer();
  serveCodexLogin(context);
  const cancel = context.mocks.deferred<void>();
  const refresh = context.mocks.deferred<void>();
  const refreshing = context.mocks.deferred<void>();
  context.mocks.api(codexDeviceAuthContract.cancel, async ({ respond }) => {
    await cancel.promise;
    return respond(200, { status: "cancelled" });
  });
  await setupPage({ context, path });
  click(await screen.findByText("Codex"));
  const connect = await findAction("button", "Connect Codex");
  await waitFor(() => {
    expect(connect).toBeEnabled();
  });
  click(connect);
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("PLAN-8261");
  context.mocks.api(
    thirdPartySubscriptionsMainContract.list,
    async ({ respond }) => {
      if (cancel.settled()) {
        refreshing.resolve();
        await refresh.promise;
      }
      return respond(200, { subscriptions: [] });
    },
  );
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(connect).toBeDisabled();
  cancel.resolve();
  await refreshing.promise;
  expect(connect).toBeDisabled();
  refresh.resolve();
  await waitFor(() => {
    expect(connect).toBeEnabled();
  });
  click(connect);
  await expect(screen.findByText("PLAN-8261")).resolves.toBeInTheDocument();
});

test("developer onboarding recognizes a saved Okou choice and allows switching plans", async () => {
  newcomer();
  mockOnboardingDraft(context, {
    step: "slack",
    answers: {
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
  await setupPage({ context, path });
  await screen.findByRole("radio", { name: /Codex/ });
  expect(screen.getAllByRole("radio")).toHaveLength(3);
  expect(screen.getByRole("radio", { name: /Claude Code/ })).not.toBeChecked();
  expect(screen.queryByText("Start with Okou")).not.toBeInTheDocument();
  expect(screen.getByRole("radio", { name: /Okou credits/ })).toBeChecked();
  await expect(findAction("button", "Continue")).resolves.toBeEnabled();
  expect(screen.queryAllByRole("progressbar", { hidden: true })).toHaveLength(
    0,
  );
  click(screen.getByRole("radio", { name: /Codex/ }));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("developers can switch to Okou credits and finish without connecting a plan", async () => {
  newcomer();
  const events = context.mocks.posthog().events;
  await setupPage({ context, path });
  await screen.findByRole("heading", { name: developerTitle });
  await expect(findAction("button", "Continue")).resolves.toBeDisabled();
  click(screen.getByText("Codex"));
  await findAction("button", "Connect Codex");
  click(screen.getByRole("radio", { name: /Okou credits/ }));
  expect(screen.getByText("No subscription needed.")).toBeInTheDocument();
  expect(
    screen.queryByText(/^Connect (Codex|Claude Code)$/),
  ).not.toBeInTheDocument();
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  await expect(findAction("button", "Connect device")).resolves.toBeVisible();
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: Completed",
      properties: expect.objectContaining({
        flow: "developer",
        provider: "none",
      }),
    }),
  );
});

test("Okou credits stay selected after refreshing computer setup and going back", async () => {
  newcomer();
  const saved = mockOnboardingDraft(context);
  await setupPage({ context, path });
  click(await screen.findByText("Okou credits"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  await waitFor(() => {
    expect(saved()?.step).toBe("ready");
  });
  const url = location.pathname + location.search;
  cleanup();
  await setupPage({ context: createTestRuntime(context), path: url });
  await screen.findByRole("heading", { name: "Connect your computer" });
  click(await findAction("button", "Back"));
  await expect(
    screen.findByRole("radio", { name: /Okou credits/ }),
  ).resolves.toBeChecked();
});

test("a mobile developer skills link without a choice offers all three options", async () => {
  newcomer();
  context.mocks.browser.matchMedia((q) => {
    return q === "(width < 640px)";
  });
  await setupPage({ context, path: "/onboarding/skills?flow=developer" });
  await screen.findByRole("heading", { name: "Choose how to start" });
  await screen.findByRole("radio", { name: /Use my Codex plan/ });
  expect(screen.getByRole("radio", { name: /Okou credits/ })).not.toBeChecked();
  expect(
    screen.getByRole("radio", { name: /Use my Claude Code plan/ }),
  ).toBeInTheDocument();
  expect(screen.getAllByRole("radio")).toHaveLength(3);
  expect(location.pathname).toBe("/onboarding/experience");
  expect(location.search).toBe("?flow=developer");
});

test("developer onboarding keeps computer setup through Back and refresh", async () => {
  newcomer();
  const saved = mockOnboardingDraft(context);
  const events = context.mocks.posthog().events;
  await setupPage({ context, path });
  click(await screen.findByText("Claude Code"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(screen.queryAllByRole("progressbar", { hidden: true })).toHaveLength(
    0,
  );
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: StepViewed",
      properties: expect.objectContaining({
        flow: "developer",
        step_key: "ready",
        step_index: 1,
        step_count: 2,
      }),
    }),
  );
  click(await findAction("button", "Back"));
  await expect(
    screen.findByRole("radio", { name: /Claude Code/ }),
  ).resolves.toBeChecked();
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  await waitFor(() => {
    return expect(saved()?.step).toBe("ready");
  });
  const url = location.pathname + location.search;
  cleanup();
  await setupPage({ context: createTestRuntime(context), path: url });
  await expect(
    findAction("link", "Download for macOS"),
  ).resolves.toHaveAttribute(
    "href",
    expect.stringContaining("/api/desktop/updates/stable/darwin/arm64/dmg"),
  );
  const clipboard = context.mocks.browser.clipboardWriteText();
  click(await findAction("button", "Copy command"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "curl -fsSL https://node.okou.ai | sh",
    ]);
  });
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("restarting at Home resumes the developer plan and counts only a successful completion", async () => {
  newcomer();
  const saved = mockOnboardingDraft(context);
  const events = context.mocks.posthog().events;
  const completions = () => {
    return events.filter((event) => {
      return event.name === "Onboarding: Completed";
    });
  };
  let available = false;
  context.mocks.api(onboardingCompleteContract.complete, ({ respond }) => {
    if (!available) {
      return respond(500, {
        error: {
          code: "UNAVAILABLE",
          message: "Workspace setup is unavailable.",
        },
      });
    }
    context.mocks.data.onboardingStatus({
      needsOnboarding: false,
      onboardingComplete: true,
    });
    return respond(200, { needsOnboarding: false, onboardingComplete: true });
  });
  await setupPage({ context, path });
  click(await screen.findByText("Codex"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  await waitFor(() => {
    expect(saved()?.step).toBe("ready");
  });
  cleanup();
  await setupPage({ context: createTestRuntime(context), path: "/" });
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(location.pathname + location.search).toBe(
    "/onboarding/ready?flow=developer",
  );
  expect(screen.queryAllByRole("progressbar", { hidden: true })).toHaveLength(
    0,
  );
  click(await findAction("button", "Continue"));
  const retry = await findAction("button", "Retry");
  expect(completions()).toHaveLength(0);
  available = true;
  click(retry);
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
  await expect(findAction("button", "Connect device")).resolves.toBeVisible();
  expect(completions()).toMatchObject([
    {
      properties: {
        flow: "developer",
        provider: "codex",
        skill_import: "not_offered",
        step_count: 2,
      },
    },
  ]);
});

test("returning developers go straight to Home", async () => {
  const events = context.mocks.posthog().events;
  await setupPage({ context, path });
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
  const build = await screen.findByRole("region", { name: "Build" });
  await expect(
    findAction("button", "Connect device", build),
  ).resolves.toBeVisible();
  expect(events).not.toContainEqual(
    expect.objectContaining({ name: "Onboarding: Completed" }),
  );
});

function directoryDevice(
  displayName: string,
  kind: RemoteDeviceConnectionKind = "desktop",
): RemoteDeviceWireItem {
  const id = crypto.randomUUID();
  return {
    id,
    displayName,
    sharedWithMe: false,
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [
      {
        id,
        displayName,
        kind,
        lastSeenAt: null,
      },
    ],
  };
}

function servePersonalComputer() {
  context.mocks.api(
    remoteDevicesContract.hasPersonalComputer,
    ({ respond }) => {
      return respond(200, { hasComputer: true });
    },
  );
}

function serveDevices(...devices: RemoteDeviceWireItem[]) {
  mockDeviceDirectory(context, () => {
    return { devices };
  });
}

function computers() {
  return [
    directoryDevice("Studio Mac"),
    directoryDevice("Linux workstation", "standalone"),
  ];
}

async function reachMacSetup() {
  newcomer();
  await setupPage({ context, path });
  click(await screen.findByText("Okou credits"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(
    screen.queryByText(/Install Okou on your Mac/),
  ).not.toBeInTheDocument();
  expect(queryAction("link", "Download for macOS")).not.toBeInTheDocument();
  expect(queryAction("button", "Copy command")).not.toBeInTheDocument();
}

test("Mac onboarding opens permissions on request and can finish without granting them", async () => {
  const { open } = macComputer({
    supportsInWindowSettings: true,
    settings: {
      keepAwake: false,
      accessibility: false,
      screenRecording: false,
      accessUpdating: false,
      profiles: [],
    },
  });
  serveDevices();
  await reachMacSetup();
  expect(screen.getByText("Local Mac")).toBeInTheDocument();
  expect(screen.getByText("Setup needed")).toBeInTheDocument();
  click(await findAction("button", "Set up computer use"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText("macOS permissions");
  click(await findAction("button", "Close", settings));
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(open).not.toHaveBeenCalled();
  const build = await screen.findByRole("region", { name: "Build" });
  click(await findAction("button", "Set up computer use", build));
  await screen.findByText("macOS permissions");
});

test("Mac onboarding shows the local computer even when another one is linked", async () => {
  macComputer({ permissionsReady: true, status: "online" });
  serveDevices(directoryDevice("Another Mac"));
  await reachMacSetup();
  expect(screen.getByText("Local Mac")).toBeInTheDocument();
  expect(screen.getByText("Online")).toBeInTheDocument();
  click(await findAction("button", "Computer use"));
  await screen.findByRole("region", { name: "This Mac" });
});

test("Mac onboarding can continue before the first computer update", async () => {
  desktop({
    subscribe: () => {
      return () => {};
    },
    open: () => {},
  });
  await reachMacSetup();
  expect(screen.getByText("Connecting…")).toBeInTheDocument();
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
});

async function finishWithComputer(computer: RemoteDeviceWireItem) {
  newcomer();
  const events = context.mocks.posthog().events;
  serveDevices(computer);
  servePersonalComputer();
  await setupPage({ context, path });
  click(await screen.findByText("Codex"));
  click(await findAction("button", "Continue"));
  await screen.findByText(`${computer.displayName} is linked to your account`);
  await expect(findAction("link", "Download for macOS")).resolves.toBeVisible();
  await expect(findAction("button", "Copy command")).resolves.toBeVisible();
  click(await findAction("button", "Continue"));
  const composer = await screen.findByRole("textbox", { name: "Message" });
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: DeveloperSetup",
      properties: expect.objectContaining({
        computer_registered: true,
        provider: "codex",
      }),
    }),
  );
  expect(JSON.stringify(events)).not.toContain(computer.displayName);
  return composer;
}

function watchHomeCard(card: "research" | "build") {
  const { events } = context.mocks.posthog();
  return (...actions: string[]) => {
    const impressions = events
      .filter(({ name, properties }) => {
        return name === "capability_card_shown" && properties?.card === card;
      })
      .map(({ properties }) => {
        return properties;
      });
    const clicks = events.filter(({ name }) => {
      return name === "capability_card_clicked";
    });
    expect(impressions).toStrictEqual(
      actions.map(() => {
        return { surface: "home", card, impression_id: expect.any(String) };
      }),
    );
    expect(clicks).toMatchObject(
      actions.map((action, index) => {
        return { properties: { ...impressions[index], action } };
      }),
    );
  };
}

test("developers can find customers and explore topics from the Research card", async () => {
  const expectClicks = watchHomeCard("research");
  await finishWithComputer(directoryDevice("Studio Mac"));
  const research = await screen.findByRole("region", { name: "Research" });
  click(await findAction("button", "Find customers", research));
  await expect(
    screen.findByText("Who would buy my product?"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Which creators reach my audience?"),
  ).resolves.toBeInTheDocument();
  click(await findAction("button", "All capabilities"));
  const restored = await screen.findByRole("region", { name: "Research" });
  click(await findAction("button", "Start research", restored));
  click(await findAction("button", "Compare competitor traffic"));
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent(
      "Compare traffic sources for products like mine",
    );
  });
  expectClicks("find_people", "explore");
});

test.each(computers())(
  "a local project lists $displayName in the computer picker",
  async (computer) => {
    const expectClicks = watchHomeCard("build");
    await finishWithComputer(computer);
    const build = await screen.findByRole("region", { name: "Build" });
    click(await findAction("button", "Choose a folder", build));
    const dialog = await screen.findByRole("dialog", {
      name: "Choose computer",
    });
    await expect(
      within(dialog).findByText(computer.displayName),
    ).resolves.toBeInTheDocument();
    expectClicks("local_project");
  },
);

test.each(computers())(
  "the computer shortcut shows $displayName in the mention menu",
  async (computer) => {
    const expectClicks = watchHomeCard("build");
    const composer = await finishWithComputer(computer);
    click(await findAction("button", "Mention your computer"));
    expect(composer).toHaveTextContent("@");
    const menu = await screen.findByTestId("chat-thread-suggestion-menu");
    await expect(
      within(menu).findByText(computer.displayName),
    ).resolves.toBeInTheDocument();
    expectClicks("mention_computer");
  },
);

test("an older Skills draft resumes at computer setup and opens the mobile composer", async () => {
  const expectClicks = watchHomeCard("build");
  newcomer();
  context.mocks.browser.matchMedia((q) => {
    return q === "(width < 640px)";
  });
  mockOnboardingDraft(context, {
    step: "skills",
    answers: {
      flow: "developer",
      industry: null,
      experienced: true,
      provider: "claudeCode",
      skillImportOutcome: "imported",
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await setupPage({ context, path: "/" });
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(location.pathname).toBe("/onboarding/ready");
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  const build = await screen.findByRole("region", { name: "Build" });
  click(await findAction("button", "Connect device", build));
  await screen.findByRole("dialog", { name: "Connect device" });
  expectClicks("connect_device");
});

test("only linking a personal computer after skipping setup enables the shortcuts", async () => {
  newcomer();
  serveDevices(
    { ...directoryDevice("Shared computer", "standalone"), sharedWithMe: true },
    directoryDevice("Phone", "android"),
    { ...directoryDevice("No connection"), connections: [] },
  );
  await setupPage({ context, path });
  click(await screen.findByText("Claude Code"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  click(await findAction("button", "Continue"));
  const cards = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  expect(
    within(cards)
      .getAllByRole("heading")
      .map((heading) => {
        return heading.textContent;
      }),
  ).toStrictEqual(["Research", "Create", "Build"]);
  await findAction("button", "Connect device");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });
  servePersonalComputer();
  context.mocks.ably.trigger("remoteDevicesChanged");
  await expect(findAction("button", "Choose a folder")).resolves.toBeVisible();
  await expect(
    findAction("button", "Mention your computer"),
  ).resolves.toBeVisible();
});
