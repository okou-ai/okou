import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  mockFeishu,
} from "./connector-integrations-test-helpers.ts";
import { installation, providerContract } from "./provider-bot-fixtures.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { expectNativeMetaClick } from "./chat-message-experience-test-helpers.ts";

const context = testContext();
const thread = chatListThread(1, "Launch checklist");
const chat = "/chats/" + thread.id;

async function openChannels(
  path: string,
  bot?: ReturnType<typeof installation>,
  configureMocks?: () => void,
) {
  for (const provider of ["feishu", "lark"] as const) {
    mockFeishu(
      context,
      bot?.platform === provider
        ? { isInstalled: true, installations: [bot] }
        : {},
      provider,
    );
  }
  configureMocks?.();
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 922,
    threads: [thread],
  });
  await setupPage({
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
      [FeatureSwitchKey.FeishuIntegration]: true,
      [FeatureSwitchKey.LarkIntegration]: true,
    },
  });
  return screen.findByRole("dialog", { name: "Settings" });
}

test.each([
  ["feishu", "Feishu"],
  ["lark", "Lark"],
] as const)(
  "%s review and back stay in the same Settings dialog over chat",
  async (provider, name) => {
    const bot = installation(provider, true);
    const dialog = await openChannels(
      chat + "?sb_type=devices&settings=channels#notes",
      bot,
    );
    const settings = within(dialog);
    const card = await findAction("link", name + ": Manage", dialog);
    click(card);
    await settings.findByRole("heading", { name: name + " bots" });
    const question = await settings.findByText(
      "Why is publishing the app waiting for approval?",
    );
    click(question);
    click(
      await findAction("button", "More options for Harbor dispatch", dialog),
    );
    click(await findAction("link", "Review guide"));
    await settings.findByRole("heading", { name: name + " review guide" });
    expect(
      settings.queryByRole("navigation", { name: "Settings section" }),
    ).toBeNull();
    expect(location.pathname).toBe(chat);
    expect(location.hash).toBe("#notes");
    click(await findAction("button", "Next", dialog));
    await expect(settings.findByLabelText("App ID")).resolves.toHaveValue(
      bot.appId,
    );
    click(await findAction("button", "Previous", dialog));
    await settings.findByRole("heading", { name: "Create an Agent app" });

    history.back();
    await settings.findByRole("heading", { name: name + " bots" });
    expect(question).toBeVisible();
    expect(
      settings.getByText(/If availability is set to All members/u),
    ).toBeVisible();
    history.forward();
    await settings.findByRole("heading", { name: name + " review guide" });
    click(await findAction("link", name + " bots", dialog));
    await settings.findByRole("heading", { name: name + " bots" });
    click(await findAction("link", "Channels", dialog));
    await settings.findByRole("heading", { name: "Channels" });
    expect(card).toBeVisible();
    expect(location.pathname + location.search + location.hash).toBe(
      chat + "?sb_type=devices&settings=channels#notes",
    );
    click(await findAction("button", "Close", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    expect(location.pathname + location.search + location.hash).toBe(
      chat + "?sb_type=devices#notes",
    );
  },
);

test("the guide link keeps native keyboard and new-tab behavior inside the bot menu", async () => {
  const user = userEvent.setup();
  const bot = installation("lark");
  const dialog = await openChannels("/settings/lark", bot);
  const trigger = await findAction(
    "button",
    "More options for Harbor dispatch",
    dialog,
  );
  trigger.focus();
  await user.keyboard("{Enter}");
  const link = await findAction("link", "Review guide");
  expect(link).toHaveAttribute(
    "href",
    "/?settings=channels&channelProvider=lark&channelBot=" + bot.id,
  );
  link.focus();
  await user.keyboard(" ");
  expect(link).toHaveFocus();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  const guide = await findAction("link", "Review guide");
  await expectNativeMetaClick(context, guide);
  expect(location.search).toBe("?settings=channels&channelProvider=lark");
  guide.focus();
  await user.keyboard("{Enter}");
  await within(dialog).findByRole("heading", { name: "Lark review guide" });
  expect(guide).not.toBeInTheDocument();
});

test("a saved Feishu draft remains in Channels until the admin leaves Settings", async () => {
  const bot = {
    ...installation("feishu"),
    setupCompleted: false,
    messageReceived: false,
  };
  context.mocks.api(providerContract("feishu").setup, ({ respond }) => {
    return respond(200, {
      ...bot,
      isInstalled: true,
      isAdmin: true,
      installationId: bot.id,
    });
  });
  const dialog = await openChannels(chat + "?settings=channels");
  const settings = within(dialog);
  click(await findAction("link", "Feishu: Connect", dialog));
  click(await findAction("link", "Add bot", dialog));
  await settings.findByRole("heading", { name: "Add a Feishu bot" });
  expect(
    settings.getByRole("navigation", { name: "Settings section" }),
  ).toBeVisible();
  click(await findAction("button", "Next", dialog));
  await fill(await settings.findByLabelText("App ID"), bot.appId);
  await fill(settings.getByLabelText("App Secret"), "test-secret");
  click(await findAction("button", "Next", dialog));
  await fill(await settings.findByLabelText("Encrypt Key"), "test-encryption");
  await fill(settings.getByLabelText("Verification Token"), "test-token");
  click(await findAction("button", "Verify and continue", dialog));
  await settings.findByRole("heading", {
    name: "Configure the OAuth redirect URL",
  });
  expect(location.pathname).toBe(chat);
  expect(new URLSearchParams(location.search).get("channelBot")).toBe(bot.id);
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(location.pathname + location.search).toBe(chat);
});

test("a bookmarked Lark guide finishes at the bot list in Settings", async () => {
  const bot = installation("lark");
  const dialog = await openChannels("/settings/lark/setup/" + bot.id, bot);
  const settings = within(dialog);
  await settings.findByRole("heading", { name: "Lark review guide" });
  for (let step = 1; step < 7; step++) {
    click(await findAction("button", "Next", dialog));
  }
  click(await findAction("button", "Done", dialog));
  await settings.findByRole("heading", { name: "Lark bots" });
  expect(location.pathname).toBe("/");
  click(
    await findAction(
      "button",
      "Channels",
      settings.getByRole("navigation", { name: "Settings section" }),
    ),
  );
  await settings.findByRole("heading", { name: "Channels" });
  expect(location.search).toBe("?settings=channels");
});

test("an old Works bookmark opens Channels in Settings", async () => {
  const dialog = await openChannels("/works");
  await within(dialog).findByRole("heading", { name: "Channels" });
  expect(location.pathname + location.search).toBe("/?settings=channels");
});

test("a Lark management link keeps the Settings navigation and can switch sections", async () => {
  const bot = {
    ...installation("lark"),
    setupCompleted: false,
    messageReceived: false,
  };
  const dialog = await openChannels("/settings/lark", bot);
  const settings = within(dialog);
  click(await findAction("button", "More options for Harbor dispatch", dialog));
  click(await findAction("link", "Manage"));
  await settings.findByRole("heading", {
    name: "Configure the OAuth redirect URL",
  });
  click(
    await findAction(
      "button",
      "Skills",
      settings.getByRole("navigation", { name: "Settings section" }),
    ),
  );
  await settings.findByRole("heading", { name: "Skills" });
  expect(location.search).toBe("?settings=skills");
  click(
    await findAction(
      "button",
      "Channels",
      settings.getByRole("navigation", { name: "Settings section" }),
    ),
  );
  await settings.findByRole("heading", { name: "Channels" });
});

test("a removed Feishu bot returns to the list without opening an empty draft", async () => {
  const dialog = await openChannels(
    "/settings/feishu/setup/" + crypto.randomUUID(),
  );
  await within(dialog).findByRole("heading", { name: "Feishu bots" });
  expect(location.pathname + location.search).toBe(
    "/?settings=channels&channelProvider=feishu",
  );
});

test("leaving a Lark draft cancels validation without affecting the next bot", async () => {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const dialog = await openChannels(
    chat + "?settings=channels",
    undefined,
    () => {
      context.mocks.api(
        providerContract("lark").checkAppId,
        async ({ request, respond }) => {
          started.resolve(request.signal);
          await release.promise;
          return respond(200, { available: true });
        },
      );
    },
  );
  const settings = within(dialog);
  click(await findAction("link", "Lark: Connect", dialog));
  click(await findAction("link", "Add bot", dialog));
  click(await findAction("button", "Next", dialog));
  await fill(await settings.findByLabelText("App ID"), "cli_original");
  await fill(settings.getByLabelText("App Secret"), "test-secret");
  click(await findAction("button", "Next", dialog));
  const request = await started.promise;
  click(await findAction("link", "Lark bots", dialog));
  await settings.findByRole("heading", { name: "Lark bots" });
  release.resolve();
  expect(request.aborted).toBeTruthy();
  click(await findAction("link", "Add bot", dialog));
  click(await findAction("button", "Next", dialog));
  await expect(settings.findByLabelText("App Secret")).resolves.toHaveValue("");
  expect(settings.getByLabelText("App ID")).toHaveValue("");
});
