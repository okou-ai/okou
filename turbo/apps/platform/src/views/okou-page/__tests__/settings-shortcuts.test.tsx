import { expect, test } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function openShortcuts(standalone: boolean, agent: string) {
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
    shortcuts: { windows: { newChat: "mod+j" }, linux: { newChat: null } },
  });
  await setupPage({ context, path: "/?settings=shortcuts" });
  const settings = await screen.findByRole("dialog");
  await within(settings).findByRole("heading", { name: "Shortcuts" });
  return settings;
}

test("installed Mac records a binding, rejects duplicates and immediately retires the old key", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  expect(within(settings).getByText(/change it for macOS/)).toBeVisible();
  expect(within(settings).queryByText(/Windows|Linux/)).toBeNull();
  expect(
    within(settings).getByText("New chat").closest("button"),
  ).toHaveTextContent("⌘N");
  click(within(settings).getByText("Toggle sidebar"));
  const recorder = await screen.findByRole("textbox", {
    name: "Press a new shortcut",
  });
  const user = userEvent.setup({ delay: null });
  await user.click(recorder);
  await user.keyboard("{Meta>}k{/Meta}");
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Search sidebar",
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
  await expect(findAction("button", "Show chat list")).resolves.toBeVisible();
});

test("installed Windows finds and resets only its modified shortcuts", async () => {
  const settings = await openShortcuts(
    true,
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
  );
  const view = within(settings);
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
  expect(getAction("button", "Reset all", settings)).toBeDisabled();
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
