import type { ShortcutOverrides } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function openShortcuts(
  standalone: boolean,
  agent: string,
  windows: ShortcutOverrides = { newChat: "mod+j" },
) {
  context.mocks.browser.userAgent(agent);
  context.mocks.browser.matchMedia((query) => {
    return (
      query.includes("min-width") ||
      (standalone && query === "(display-mode: standalone)")
    );
  });
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: { windows, linux: { newChat: null } },
  });
  await setupPage({ context, path: "/?settings=shortcuts" });
  const settings = await screen.findByRole("dialog");
  await within(settings).findByRole("heading", { name: "Keyboard" });
  return settings;
}

test("Keyboard and Chat share the send key even on the web", async () => {
  const settings = await openShortcuts(
    false,
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  const view = within(settings);
  const app = view.getByRole("group", { name: "App" });
  const choices = view.getByRole("radiogroup", { name: "Send message" });
  await waitFor(() => {
    expect(getAction("radio", "Enter", choices)).toBeChecked();
    expect(choices).not.toHaveAttribute("aria-disabled", "true");
  });
  click(getAction("radio", "⌘ Enter", choices));
  await waitFor(() => {
    expect(getAction("radio", "⌘ Enter", choices)).toBeChecked();
  });

  click(getAction("button", "Chat", settings));
  await view.findByRole("heading", { name: "Chat" });
  const enter = getAction("radio", "Enter", settings);
  await waitFor(() => {
    expect(getAction("radio", "⌘ Enter", settings)).toBeChecked();
  });
  click(enter);
  await waitFor(() => {
    expect(enter).toBeChecked();
  });

  click(getAction("button", "Keyboard", app));
  await view.findByRole("heading", { name: "Keyboard" });
  await fill(
    view.getByRole("searchbox", { name: "Search shortcuts" }),
    "⌘ Enter",
  );
  await view.findByRole("heading", { name: "Chats" });
  expect(getAction("radio", "Enter", settings)).toBeChecked();
});

test("installed Mac records a binding, rejects duplicates and immediately retires the old key", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  expect(within(settings).getByText(/macOS app/)).toBeInTheDocument();
  expect(within(settings).queryByText(/Windows|Linux/)).toBeNull();
  expect(
    within(settings).getByText("New chat").closest("button"),
  ).toHaveTextContent("⌘N");
  click(within(settings).getByText("Toggle sidebar"));
  const recorder = await screen.findByRole("textbox", {
    name: "Press a new shortcut",
  });
  const user = userEvent.setup({ delay: null });
  expect(recorder).toHaveFocus();
  await user.keyboard("{Meta>}k{/Meta}");
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Search sidebar",
  );
  expect(getAction("button", "Save")).toBeDisabled();
  await user.keyboard("{Meta>}{Shift>}b{/Shift}{/Meta}");
  expect(screen.getByRole("alert")).toHaveTextContent("Toggle right panel");
  await user.keyboard("{Meta>}{Shift>}{ArrowUp}{/Shift}{/Meta}");
  expect(screen.getByRole("alert")).toHaveTextContent(
    "reserved or unsupported",
  );
  expect(getAction("button", "Save")).toBeDisabled();
  await user.keyboard("{Meta>}j{/Meta}");
  click(getAction("button", "Save"));
  await within(settings).findByLabelText(/Reset Toggle sidebar/);
  click(getAction("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeVisible();
  });
  const hide = await findAction("button", "Hide chat list");
  await user.keyboard("{Meta>}b{/Meta}");
  expect(hide).toBeVisible();
  await user.keyboard("{Meta>}j{/Meta}");
  await findAction("button", "Show chat list");
});

test("installed Windows finds and resets only its modified shortcuts", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
  );
  const view = within(settings);
  expect(getAction("radio", "Ctrl Enter", settings)).toBeInTheDocument();
  expect(view.getByText("New chat").closest("button")).toHaveTextContent(
    "CtrlJ",
  );
  click(getAction("button", "Modified1", settings));
  expect(view.queryByText("Toggle sidebar")).toBeNull();
  click(getAction("button", "Reset all", settings));
  const dialog = await screen.findByRole("dialog", {
    name: "Reset all shortcuts for Windows?",
  });
  click(getAction("button", "Reset all", dialog));
  await waitFor(() => {
    expect(view.getByText("New chat").closest("button")).toHaveTextContent(
      "CtrlN",
    );
  });
  // Nothing is left to filter or reset, so both controls leave the toolbar.
  expect(queryAction("button", "Reset all", settings)).toBeNull();
  expect(queryAction("button", "Modified", settings)).toBeNull();
});

test("a pending shortcut reset still protects the profile after reopening Keyboard", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
    { newChat: "mod+j", toggleChatList: "mod+y" },
  );
  const view = within(settings);
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const profiles: ShortcutOverrides[] = [];
  context.mocks.api(
    userPreferencesContract.update,
    async ({ body, respond }) => {
      const overrides = body.shortcuts?.overrides ?? {};
      profiles.push(overrides);
      if (profiles.length === 1) {
        started.resolve();
        await release.promise;
      }
      return respond(200, {
        ...defaultPreferences(),
        shortcuts: { windows: overrides },
      });
    },
  );
  click(view.getByLabelText(/Reset New chat/));
  await started.promise;
  click(getAction("button", "Chat", settings));
  await view.findByRole("heading", { name: "Chat" });
  click(
    getAction("button", "Keyboard", view.getByRole("group", { name: "App" })),
  );
  await view.findByRole("heading", { name: "Keyboard" });
  expect(view.getByLabelText(/Reset Toggle sidebar/)).toBeDisabled();
  release.resolve();
  await waitFor(() => {
    expect(view.getByText("New chat").closest("button")).toHaveTextContent(
      "CtrlN",
    );
    expect(view.getByText("Toggle sidebar").closest("button")).toBeEnabled();
  });
  click(view.getByLabelText(/Reset Toggle sidebar/));
  await waitFor(() => {
    expect(
      view.getByText("Toggle sidebar").closest("button"),
    ).toHaveTextContent("CtrlB");
  });
  expect(profiles).toStrictEqual([{ toggleChatList: "mod+y" }, {}]);
});

test("Linux can remove a shortcut and restore it individually", async () => {
  const view = within(
    await openShortcuts(true, "Mozilla/5.0 (X11; Linux x86_64)"),
  );
  expect(view.getByText("New chat").closest("button")).toHaveTextContent(
    "Unassigned",
  );
  click(view.getByLabelText(/Reset New chat/));
  await waitFor(() => {
    expect(view.getByText("New chat").closest("button")).toHaveTextContent(
      "CtrlN",
    );
  });
  click(view.getByText("New chat"));
  click(await findAction("button", "Remove shortcut"));
  await waitFor(() => {
    expect(view.getByText("New chat").closest("button")).toHaveTextContent(
      "Unassigned",
    );
  });
});

test("a web tab always shows searchable read-only defaults even with stored bindings", async () => {
  const view = within(
    await openShortcuts(false, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"),
  );
  await fill(
    view.getByRole("searchbox", { name: "Search shortcuts" }),
    "New chat",
  );
  expect(view.getByText("New chat").parentElement).toHaveTextContent(
    "CtrlShiftO",
  );
  expect(view.queryByText("Toggle sidebar")).toBeNull();
  expect(view.getByText("New chat").closest("button")).toBeNull();
});

test("installing the open Web tab activates the saved Linux profile and leaving restores Web defaults", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (X11; Linux x86_64)");
  const desktop = (query: string) => {
    return query.includes("min-width");
  };
  const media = context.mocks.browser.matchMedia(desktop);
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: {
      linux: { toggleChatList: "mod+alt+h" },
      mac: { toggleChatList: null },
    },
  });
  await setupPage({ context, path: "/?settings=shortcuts" });
  const settings = await screen.findByRole("dialog");
  const view = within(settings);
  await view.findByText(/Install Okou on your computer/);
  expect(view.getByText("New chat").parentElement).toHaveTextContent(
    "CtrlShiftO",
  );
  act(() => {
    media.setMatches((query) => {
      return desktop(query) || query === "(display-mode: standalone)";
    });
  });
  await view.findByText(/Linux app/);
  expect(view.getByText("Toggle sidebar").closest("button")).toHaveTextContent(
    "CtrlAltH",
  );
  expect(view.getByText("New chat").closest("button")).toHaveTextContent(
    "CtrlN",
  );
  click(getAction("button", "Modified1", settings));
  act(() => {
    media.setMatches(desktop);
  });
  await view.findByText(/Install Okou on your computer/);
  expect(view.getByText("New chat").parentElement).toHaveTextContent(
    "CtrlShiftO",
  );
  expect(view.getByText("Toggle sidebar").closest("button")).toBeNull();
  click(getAction("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeVisible();
  });
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Control>}{Alt>}h{/Alt}{/Control}");
  await findAction("button", "Hide chat list");
  await user.keyboard("{Control>}b{/Control}");
  await findAction("button", "Show chat list");
});

test("keyboard activation focuses the recorder and Escape returns focus without saving", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
  );
  const row = within(settings).getByText("Toggle sidebar").closest("button");
  if (!row) {
    throw new Error("Missing shortcut button");
  }
  row.focus();
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Enter}");
  const recorder = await screen.findByRole("textbox", {
    name: "Press a new shortcut",
  });
  expect(recorder).toHaveFocus();
  await user.keyboard("{Control>}h{/Control}");
  expect(recorder).toHaveValue("Ctrl+H");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(row).toHaveFocus();
  });
  expect(row).toHaveTextContent("CtrlB");
});

test("disabling shortcut customization protects the direct link and leaves installed defaults active", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
  context.mocks.browser.matchMedia((query) => {
    return (
      query.includes("min-width") || query === "(display-mode: standalone)"
    );
  });
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: { windows: { toggleChatList: null } },
  });
  await setupPage({
    context,
    path: "/?settings=shortcuts",
    featureSwitches: { [FeatureSwitchKey.CustomShortcuts]: false },
  });
  const settings = await screen.findByRole("dialog");
  await within(settings).findByRole("heading", { name: "Preference" });
  expect(within(settings).queryByText("Keyboard")).toBeNull();
  click(getAction("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeVisible();
  });
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Control>}b{/Control}");
  await findAction("button", "Show chat list");
});

test("a saved panel toggle still works alongside a legacy binding", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (X11; Linux x86_64)");
  context.mocks.browser.matchMedia((query) => {
    return (
      query.includes("min-width") || query === "(display-mode: standalone)"
    );
  });
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: {
      linux: { togglePanelPin: "mod+alt+h", toggleWorkspacePanel: "mod+alt+p" },
    },
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const toggle = await findAction("button", "Toggle right panel");
  expect(toggle).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Alt+P Control+Alt+P",
  );
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Control>}{Alt>}p{/Alt}{/Control}");
  await expect(
    findAction("button", "Toggle right panel"),
  ).resolves.toHaveAttribute("aria-pressed", "true");
});

test("panel fullscreen shortcut defaults to Mod+Alt+E and can be remapped in Keyboard settings", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  const view = within(settings);
  const row = view.getByText("Toggle panel fullscreen").closest("button");
  expect(row).toHaveTextContent("⌘⌥E");
  click(row!);
  const recorder = await screen.findByRole("textbox", {
    name: "Press a new shortcut",
  });
  const user = userEvent.setup({ delay: null });
  expect(recorder).toHaveFocus();
  await user.keyboard("{Meta>}{Alt>}z{/Alt}{/Meta}");
  click(getAction("button", "Save"));
  await waitFor(() => {
    expect(
      view.getByText("Toggle panel fullscreen").closest("button"),
    ).toHaveTextContent("⌘⌥Z");
  });
});
