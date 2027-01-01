import { openWorkspaceFeed } from "./sidebar-account-test-helpers.ts";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { RUN_THREAD_ID } from "./chat-capability-test-helpers.ts";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockBrowserViewer,
  openBrowserChat,
  remoteBrowserInput,
} from "./conversation-browser-fixtures.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { sendText } from "./chat-run-test-fixtures.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";

const context = testContext();

const handback = "I'm done in the browser. Please continue.";

async function openPage(working: boolean) {
  const { open, cdp } = await openBrowserChat(context, "live", false, {
    working,
    completed: !working,
  });
  click(open);
  const input = await remoteBrowserInput();
  const canvas = await screen.findByRole("img", { name: /live.*view/i });
  vi.spyOn(canvas, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 1600, 400),
  );
  function touch(x: number, y: number) {
    const point = {
      pointerType: "mouse",
      pointerId: 1,
      clientX: x,
      clientY: y,
      button: 0,
      isPrimary: true,
    };
    fireEvent.pointerDown(canvas, { ...point, buttons: 1 });
    fireEvent.mouseDown(canvas, { ...point, detail: 1, buttons: 1 });
    fireEvent.pointerUp(canvas, { ...point, buttons: 0 });
    fireEvent.mouseUp(canvas, { ...point, detail: 1, buttons: 0 });
  }
  return { input, cdp, touch };
}
async function giveBack() {
  const button = await findFastControl("button", "Hand back");
  await waitFor(() => {
    return expect(button).toBeEnabled();
  });
  click(button);
  await screen.findByText(handback);
  await expect(findFastControl("button", "Take over")).resolves.toBeEnabled();
}

test("chat-navigation-browser-029 A browser URL accepts repeated input while takeover is pending and hands back in order", async () => {
  const { cdp } = mockBrowserViewer(context, "live");
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const sent = context.mocks.deferred<void>();
  const actions: string[] = [];
  context.mocks.api(browserContract.takeOver, async ({ params, respond }) => {
    started.resolve();
    await release.promise;
    actions.push("take over " + params.threadId);
    return respond(200, {});
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    actions.push(body.prompt + " " + body.threadId);
    sent.resolve();
    return respond(201, {
      threadId: RUN_THREAD_ID,
      createdAt: "2026-11-20T12:00:01.000Z",
    });
  });
  await setupPage({
    context,
    path: "/?pnl_type=browser&pnl_threadId=" + RUN_THREAD_ID,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.CloudBrowserPanel]: true },
  });
  const input = await remoteBrowserInput();
  input.focus();
  try {
    await userEvent.setup({ delay: null }).keyboard("jk");
    await started.promise;
    await screen.findByText("You're in control");
    await waitFor(() => {
      return expect(cdp.inputForTarget("review-page")).toContainEqual(
        expect.objectContaining({
          method: "Input.dispatchKeyEvent",
          params: expect.objectContaining({ key: "k" }),
        }),
      );
    });
    click(await findFastControl("button", "Hand back"));
    await expect(findFastControl("button", "Take over")).resolves.toBeEnabled();
  } finally {
    release.resolve();
  }
  await sent.promise;
  expect(actions).toStrictEqual([
    "take over " + RUN_THREAD_ID,
    handback + " " + RUN_THREAD_ID,
  ]);
});
test("chat-navigation-browser-032 A letterbox click leaves the run working while accepted page typing transfers control", async () => {
  const { input, cdp, touch } = await openPage(true);
  const button = await findFastControl("button", "Take over");
  touch(4, 200);
  expect(button).toHaveTextContent("Take over");
  input.focus();
  await userEvent.setup({ delay: null }).keyboard("k");
  await screen.findByText("You're in control");
  await waitFor(() => {
    return expect(cdp.inputForTarget("review-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.dispatchKeyEvent",
        params: expect.objectContaining({ key: "k" }),
      }),
    );
  });
  expect(
    cdp.inputForTarget("review-page").some((r) => {
      return (
        r.method === "Input.dispatchMouseEvent" &&
        r.params?.type === "mousePressed"
      );
    }),
  ).toBeFalsy();
});
test("chat-navigation-browser-036 A member signs in between runs and Hand back starts one continuing chat turn", async () => {
  const { touch } = await openPage(false);
  await screen.findByText(/Please sign in to the billing site\./);
  touch(800, 200);
  await expect(screen.findByText("You're in control")).resolves.toBeVisible();
  await giveBack();
});

test("A new chat turn leaves the browser under member control until explicit handback", async () => {
  await openPage(false);
  click(await findFastControl("button", "Take over"));
  await screen.findByText("You're in control");
  await sendText("Summarize the invoices while I sign in");
  await screen.findByText("Summarize the invoices while I sign in");
  expect(screen.getByText("You're in control")).toBeVisible();
  await giveBack();
});

async function chooseTab(title: string) {
  click(await findFastControl("button", "All tabs"));
  click(await findFastControl("button", title));
}

test("chat-navigation-browser-008 The breadcrumb tab menu lists all twelve pages, switches to Page 12, and closes a tab", async () => {
  const { open } = await openBrowserChat(context, "live", false, {
    many: true,
  });
  click(open);
  await remoteBrowserInput();
  const picker = await findFastControl("button", "All tabs");
  expect(picker).toHaveTextContent("Example");
  expect(picker).toHaveTextContent("12");
  await chooseTab("Page 12");
  await waitFor(() => {
    expect(picker).toHaveTextContent("Page 12");
    expect(screen.getByLabelText("Address")).toHaveValue(
      "https://page12.example",
    );
  });
  click(picker);
  await expect(findFastControl("button", "Example")).resolves.toBeVisible();
  click(await findFastControl("button", "Close Page 12"));
  await waitFor(() => {
    expect(picker).toHaveTextContent("11");
  });
});

test("The embedded cloud browser header aligns with Device panel controls and stops on Power", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const { open, closedThreads } = await openBrowserChat(
    context,
    "live",
    false,
    {
      workspaceMode: true,
    },
  );
  click(open);
  await remoteBrowserInput();
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  await expect(
    findFastControl("button", "All tabs", panel),
  ).resolves.toHaveTextContent("Invoices");
  await expect(
    findFastControl("button", "Take over", panel),
  ).resolves.toBeVisible();
  await expect(
    findFastControl("button", "New tab", panel),
  ).resolves.toBeVisible();
  await expect(
    findFastControl("button", "Browser settings", panel),
  ).resolves.toBeVisible();
  expect(
    queryFastControl("button", "Open in the right panel", panel),
  ).toBeNull();
  click(await findFastControl("button", "Stop browser", panel));
  await waitFor(() => {
    expect(closedThreads).toHaveLength(1);
  });
});
test("chat-navigation-browser-021 Workspace search belongs to the chat editor and returns focus there after Escape", async () => {
  const { open } = await openBrowserChat(context, "live");
  click(open);
  await remoteBrowserInput();
  const address = screen.getByLabelText("Address"),
    editor = await findComposerEditor(),
    user = userEvent.setup({ delay: null });
  const shortcut = (el: HTMLElement) => {
    el.focus();
    fireEvent.keyDown(el, {
      key: "F",
      code: "KeyF",
      ctrlKey: true,
      shiftKey: true,
    });
  };
  shortcut(address);
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(address).toHaveFocus();
  shortcut(editor);
  const dialog = await screen.findByRole("dialog");
  await expect(
    within(dialog).findByPlaceholderText(/Search workspace/i),
  ).resolves.toBeVisible();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(editor).toHaveFocus();
  });
});
test("chat-navigation-browser-023 A mobile standalone chat opens Browser from More actions and returns from the started viewer", async () => {
  await openBrowserChat(context, "stopped", false, { mobile: true });
  click(await findFastControl("button", "More actions"));
  click(await screen.findByText(/Open browser/i));
  click(await findFastControl("button", "Start browser"));
  await remoteBrowserInput();
  const external = await findFastControl("link", "Open in a new window");
  expect(external).toHaveAttribute("target", "_blank");
  expect(external.getAttribute("href")).toContain("/browsers/");
  click(await findFastControl("button", /close.*browser/i));
  await waitFor(() => {
    return expect(external).not.toBeInTheDocument();
  });
  await expect(findComposerEditor()).resolves.toBeVisible();
});
test("chat-navigation-browser-025 The closed browser input stays retired and only the reopened viewer can send new text and keys", async () => {
  const { open, cdp, closedThreads } = await openBrowserChat(
    context,
    "stopped",
  );
  click(open);
  await expect(screen.findByText("Browser not live")).resolves.toBeVisible();
  click(await findFastControl("button", "Start browser"));
  const first = await remoteBrowserInput();
  click(await findFastControl("button", /close.*browser/i));
  await waitFor(() => {
    return expect(first).not.toBeInTheDocument();
  });
  await expect(findComposerEditor()).resolves.toBeVisible();
  fireEvent.keyDown(first, { key: "q", code: "KeyQ" });
  expect(closedThreads).toHaveLength(1);
  click(open);
  click(await findFastControl("button", "Start browser"));
  const next = await remoteBrowserInput();
  await userEvent.setup({ delay: null }).type(next, "w{Enter}");
  await waitFor(() => {
    return expect(cdp.inputForTarget("review-page")).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          method: "Input.dispatchKeyEvent",
          params: expect.objectContaining({ text: "w" }),
        }),
        expect.objectContaining({
          method: "Input.dispatchKeyEvent",
          params: expect.objectContaining({ key: "Enter" }),
        }),
      ]),
    );
  });
  expect(
    cdp.inputForTarget("review-page").some((msg) => {
      return msg.params?.key === "q";
    }),
  ).toBeFalsy();
});

test("chat-navigation-browser-017 Off persists across embedded viewer sizing menus", async () => {
  const { open } = await openBrowserChat(context, "live");
  click(open);
  await remoteBrowserInput();
  const settings = await screen.findByLabelText("Browser settings");
  async function sizing() {
    await userEvent.click(settings);
    const windowSize = await screen.findByText("Window size", {
      selector: '[role="menuitem"]',
    });
    await userEvent.hover(windowSize);
    return (await screen.findByText("Off")).closest<HTMLElement>(
      '[role="menuitemradio"]',
    )!;
  }
  const off = await sizing();
  expect(
    screen.getByText("Follow panel").closest('[role="menuitemradio"]'),
  ).toBeChecked();
  await userEvent.click(off);
  await waitFor(() => {
    expect(settings).toHaveAttribute("aria-expanded", "false");
  });
  await expect(sizing()).resolves.toBeChecked();
  await userEvent.click(settings);
  await waitFor(() => {
    expect(
      screen.queryByText("Off", { selector: '[role="menuitemradio"] *' }),
    ).toBeNull();
  });
  await userEvent.click(settings);
  await screen.findByText("Window size", { selector: '[role="menuitem"]' });
  expect(
    screen.queryByText("Off", { selector: '[role="menuitemradio"] *' }),
  ).toBeNull();
});

test("chat-navigation-browser-003 A denied Browser card opens an authorization placeholder while the original card stays visible", async () => {
  const { card, open } = await openBrowserChat(context, "denied");
  click(open);
  const close = await findFastControl("button", /close.*browser/i);
  expect(close).toBeEnabled();
  expect(card).toBeVisible();
  await expect(
    screen.findAllByText("Cloud browser is not enabled for this chat"),
  ).resolves.toHaveLength(2);
  expect(
    screen.queryByRole("textbox", { name: "Remote browser input" }),
  ).toBeNull();
  expect(screen.queryByText("Browser not live")).toBeNull();
});
test("chat-navigation-browser-026 Opening a stopped Browser from chat exposes Start browser", async () => {
  const { open } = await openBrowserChat(context, "stopped");
  click(open);
  await screen.findByText("Browser not live");
  await expect(
    findFastControl("button", "Start browser"),
  ).resolves.toBeEnabled();
});
test("collapsing and restoring a live browser preserves the viewer connection", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const { requests } = await openBrowserChat(context, "live", false, {
    direct: true,
  });
  const input = await remoteBrowserInput();
  const key = { key: "B", code: "KeyB", shiftKey: true, ctrlKey: true };
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(input).toBeInTheDocument();
    expect(input.closest("[hidden]")).not.toBeNull();
  });
  fireEvent.keyDown(document, key);
  await expect(remoteBrowserInput()).resolves.toBe(input);
  expect(requests).toStrictEqual({ viewer: 1, open: 0 });
});

test("leaving a chat while its browser card refreshes keeps the new page active", async () => {
  const { open } = await openBrowserChat(context, "live");
  await waitFor(() => {
    expect(open).toHaveAttribute("data-browser-session-status", "active");
  });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ respond }) => {
    started.resolve();
    await release.promise;
    return respond(404, {
      error: {
        code: "BROWSER_NOT_FOUND",
        message: "Managed browser not found",
      },
    });
  });
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: RUN_THREAD_ID,
  });
  await started.promise;

  click(await findFastControl("link", "Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  release.resolve();
  expect(open).not.toBeInTheDocument();
});

test("a direct Browser stays connected when the main page changes and history only restores the selected window", async () => {
  const { requests, cdp } = await openBrowserChat(context, "live", false, {
    direct: true,
    workspaceMode: true,
  });
  const input = await remoteBrowserInput();
  const query = location.search;
  const feedPath = await openWorkspaceFeed();
  expect(location.pathname + location.search).toBe(feedPath + query);
  expect(input).toBeEnabled();
  await userEvent.setup({ delay: null }).type(input, "z");
  await waitFor(() => {
    expect(cdp.inputForTarget("review-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.dispatchKeyEvent",
        params: expect.objectContaining({ text: "z" }),
      }),
    );
  });
  window.history.back();
  await findComposerEditor();
  expect(input).toBeInTheDocument();
  window.history.forward();
  await waitFor(() => {
    expect(location.pathname).toBe(feedPath);
  });
  expect(input).toBeInTheDocument();
  expect(requests).toStrictEqual({ viewer: 1, open: 0 });
});

test("changing only Browser history keeps the left draft and never starts a stopped session", async () => {
  const { open, requests } = await openBrowserChat(context, "stopped");
  const editor = await findComposerEditor();
  await userEvent.setup({ delay: null }).type(editor, "Draft");
  click(open);
  await screen.findByText("Browser not live");
  window.history.back();
  await waitFor(() => {
    expect(screen.queryByText("Browser not live")).toBeNull();
  });
  window.history.forward();
  await screen.findByText("Browser not live");
  expect(editor).toBeInTheDocument();
  expect(editor).toHaveTextContent("Draft");
  expect(requests).toStrictEqual({ viewer: 2, open: 0 });
});

test("chat-navigation-browser-001 A reclaimed Browser waits for Start and sends typed input to the resumed page", async () => {
  const { open, setStatus, cdp, resumed, release } = await openBrowserChat(
    context,
    "live",
    true,
  );
  expect(open).toHaveAttribute("data-browser-session-status", "active");
  setStatus("stopped");
  click(open);
  try {
    await screen.findByText("Browser not live");
    expect(resumed.settled()).toBeFalsy();
    click(await findFastControl("button", "Start browser"));
    await resumed.promise;
    expect(
      screen
        .queryByRole("textbox", { name: "Remote browser input" })
        ?.matches(":enabled") ?? false,
    ).toBeFalsy();
    release.resolve();
    const input = await remoteBrowserInput();
    await userEvent.setup({ delay: null }).type(input, "r");
    await waitFor(() => {
      return expect(cdp.inputForTarget("review-page")).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            method: "Input.dispatchKeyEvent",
            params: expect.objectContaining({ text: "r" }),
          }),
        ]),
      );
    });
  } finally {
    if (!release.settled()) {
      release.resolve();
    }
  }
});
test("chat-navigation-browser-002 Reopening the previously started Browser rechecks authorization before exposing the viewer", async () => {
  const { open, setStatus } = await openBrowserChat(context, "stopped");
  click(open);
  click(await findFastControl("button", "Start browser"));
  await remoteBrowserInput();
  setStatus("denied");
  click(await findFastControl("button", /close.*browser/i));
  await waitFor(() => {
    return expect(
      screen.queryByRole("textbox", { name: "Remote browser input" }),
    ).toBeNull();
  });
  click(open);
  await screen.findByText("Cloud browser is not enabled for this chat");
  expect(
    screen.queryByRole("textbox", { name: "Remote browser input" }),
  ).toBeNull();
  // The summary card learns the changed authorization independently.
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: RUN_THREAD_ID,
  });
  await waitFor(() => {
    return expect(
      screen.getAllByText("Cloud browser is not enabled for this chat"),
    ).toHaveLength(2);
  });
  expect(
    screen.queryByRole("textbox", { name: "Remote browser input" }),
  ).toBeNull();
});
