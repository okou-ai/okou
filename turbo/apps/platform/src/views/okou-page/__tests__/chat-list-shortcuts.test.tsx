import {
  chatThreadMetadataContract,
  chatThreadPinOrderContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  act,
  screen,
  waitFor,
  within,
  fireEvent,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import type {
  DesktopApplicationMenu,
  DesktopMenuCommand,
} from "../../../lib/desktop-menu.ts";
import { setupPage, click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  chatListThread,
  installChatListStream,
  installActiveChatBoundaries,
  sidebarThreadLinks,
  sidebarThreadTitles,
} from "./chat-list-test-helpers.ts";
import {
  installContinuityWorkspace,
  textContinuityDraft,
  continuitySidebarLink,
} from "./chat-continuity-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { getButtonByName } from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { completedMarkdownReply } from "./markdown-page-test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";

const context = testContext();

const guideLabel = "Workspace guide";
const publicMetadata = {
  embeds: { guide: { icon: "trophy", label: guideLabel } },
} as const;
const guideUser = { id: "robin", fullName: "Robin", publicMetadata } as const;

const history = [
  chatListThread(2, "Field notes"),
  chatListThread(7, "Design notes"),
  chatListThread(19, "Release notes"),
] as const;

const [older, middle, newest] = history;

async function openHistory(path: string) {
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  installActiveChatBoundaries(context);
  context.mocks.api(chatThreadMetadataContract.get, ({ params, respond }) => {
    const row = history.find((item) => {
      return item.id === params.id;
    });
    if (!row) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Unknown thread" },
      });
    }
    return respond(200, {
      ...row,
      selectedModel: row.selectedModel ?? null,
      serviceTier: null,
      modelSettings: {},
      muted: false,
      workspace: row.workspace ?? null,
      computerUseHostId: null,
      cloudBrowserEnabled: true,
    });
  });
  installChatListStream(context, { caseId: 288, snapshot: history });
  await setupPage({
    context,
    path,
  });
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).toHaveAttribute(
      "href",
      `/chats/${newest.id}`,
    );
  });
}

const up = "{Control>}{Shift>}{ArrowUp}{/Shift}{/Control}";

const down = "{Control>}{Shift>}{ArrowDown}{/Shift}{/Control}";

test("chat-list-entry-navigation-002 traverses New chat, For you and the most recent thread in both directions", async () => {
  await openHistory(`/chats/${newest.id}`);
  const user = userEvent.setup({ delay: null });
  await screen.findByText("Release notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await user.keyboard(up);
  await waitFor(() => {
    return expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard(up);
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(
      screen.getByText("New chat", { selector: '[aria-current="page"] *' }),
    ).toBeInTheDocument();
  });
  await user.keyboard(down);
  await waitFor(() => {
    return expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard(down);
  await waitFor(() => {
    expect(sidebarThreadLinks()[0]).toHaveAttribute("aria-current", "page");
    expect(location.pathname).toBe(`/chats/${newest.id}`);
  });
});

test("Clicking a different chat supersedes a shortcut still looking up the adjacent row", async () => {
  await openHistory("/chats/" + newest.id);
  await screen.findByText("Release notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  const fieldNotes = await findFastControl("link", "Field notes");
  const unhandled = fireEvent.keyDown(document, {
    key: "ArrowDown",
    code: "ArrowDown",
    ctrlKey: true,
    shiftKey: true,
  });
  expect(unhandled).toBeFalsy();
  click(fieldNotes);
  await screen.findByText("Field notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await findComposerEditor();
  expect(location.pathname).toBe("/chats/" + older.id);
});

test("chat-list-entry-navigation-003 moves the focused side chat while keeping the main conversation open", async () => {
  const path = `/chats/${older.id}`;
  await openHistory(`${path}?pnl_type=chat&pnl_threadId=${newest.id}`);
  const user = userEvent.setup({ delay: null });
  const sideTitle = await screen.findByText("Release notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  const pane = sideTitle.closest<HTMLElement>('[aria-label="Chat thread"]')!;
  const composer = await within(pane).findByRole("textbox", {
    name: "Message",
  });
  await user.click(composer);
  await user.keyboard(up);
  expect(location.pathname).toBe(path);
  expect(new URL(location.href).searchParams.get("pnl_threadId")).toBe(
    newest.id,
  );
  await user.keyboard(down);
  await waitFor(() => {
    expect(new URL(location.href).searchParams.get("pnl_threadId")).toBe(
      middle.id,
    );
    expect(
      screen.getByText("Design notes", {
        selector: '[data-testid="chat-thread-header-title"]',
      }),
    ).toBeInTheDocument();
  });
  expect(location.pathname).toBe(path);
  expect(
    sidebarThreadLinks().find((link) => {
      return link.pathname === path;
    }),
  ).toHaveAttribute("aria-current", "page");
});

async function sidebar(size: number, standalone: boolean) {
  context.mocks.browser.userAgent(
    standalone
      ? "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/135.0 Safari/537.36"
      : "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/135.0",
  );
  context.mocks.browser.platform(standalone ? "MacIntel" : "Win32");
  context.mocks.browser.matchMedia((q) => {
    return (
      q.includes("min-width") ||
      (standalone && q === "(display-mode: standalone)")
    );
  });
  const threads = Array.from({ length: size }, (_, i) => {
    return chatListThread(i + 1, "Chat " + (i + 1));
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 800,
    threads,
  });
  await setupPage({
    context,
    ...pageOptions,
    auth: {
      ...pageOptions.auth,
      user: { ...pageOptions.auth.user, publicMetadata },
    },
    path: "/chats/" + threads[0]!.id,
  });
  await findFastControl("link", "Chat 1");
  return threads;
}

test("thread-list-number-shortcuts-002 The standalone Mac shortcut opens the ninth visible chat and clears its hints", async () => {
  const threads = await sidebar(9, true);
  await findAction("button", guideLabel);
  const user = userEvent.setup({ delay: null });
  // The chat list orders unpinned conversations newest first.
  const ninth = await findFastControl("link", "Chat 1");
  click(await findFastControl("link", "Chat 9"));
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + threads[8]!.id);
  });
  await user.keyboard("{Meta>}");
  await within(ninth).findByText("⌘9", { selector: "kbd" });
  await user.keyboard("9{/Meta}");
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + threads[0]!.id);
  });
  expect(screen.queryByText("⌘9", { selector: "kbd" })).toBeNull();
});

test("thread-list-number-shortcuts-003 The browser retains its Ctrl+1 shortcut while a chat is open", async () => {
  const threads = await sidebar(2, false);
  const event = new KeyboardEvent("keydown", {
    key: "1",
    code: "Digit1",
    ctrlKey: true,
    bubbles: true,
    cancelable: true,
  });
  fireEvent(document.body, event);
  expect(event.defaultPrevented).toBeFalsy();
  expect(location.pathname).toBe("/chats/" + threads[0]!.id);
  expect(screen.queryByText(/(?:Ctrl\+|⌘)1/, { selector: "kbd" })).toBeNull();
});

const titles = ["First pin", "Middle pin", "Last pin"] as const;
const raised = ["Middle pin", "First pin", "Last pin"] as const;
async function pins(middleDraft?: string) {
  const threads = titles.map((title, i) => {
    return chatListThread(i + 1, title, {
      pinOrder: `a${i}`,
      pinnedAt: "2026-06-07T12:00:00Z",
    });
  });
  const world = installContinuityWorkspace(context, {
    caseId: 179,
    threads,
    drafts: middleDraft
      ? new Map([[threads[1]!.id, textContinuityDraft(middleDraft)]])
      : undefined,
  });
  context.mocks.api(chatThreadPinOrderContract.reorder, ({ respond }) => {
    return respond(204);
  });
  await setupPage({ context, path: "/?compose=1", ...world.pageOptions });
  await order(titles);
  return threads.map((row) => {
    return row.id;
  });
}
async function order(expected: readonly string[]) {
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual(expected);
  });
}
function shortcut(direction: "Up" | "Down") {
  if (!document.activeElement) {
    throw new Error("No keyboard target");
  }
  fireEvent.keyDown(document.activeElement, {
    key: "Arrow" + direction,
    altKey: true,
    shiftKey: true,
  });
}
function chatMenu(thread: string) {
  const row = continuitySidebarLink(thread).closest<HTMLElement>(
    "[data-sidebar-chat-thread-row-id]",
  );
  if (!row) {
    throw new Error("Missing sidebar row");
  }
  return getButtonByName("Open chat menu", row);
}
test.each([
  ["chat-pin-shortcuts-005", "link"],
  ["chat-pin-shortcuts-006", "menu"],
] as const)(
  "%s Moving a pin from its %s keeps the new chat and focused control",
  async (_id, control) => {
    const [, middle] = await pins();
    const locationBefore = location.href;
    const target =
      control === "link" ? continuitySidebarLink(middle!) : chatMenu(middle!);
    target.focus();
    shortcut("Up");
    await order(raised);
    expect(target).toHaveFocus();
    expect(location.href).toBe(locationBefore);
  },
);
test("chat-pin-shortcuts-004 The outer pins stop at their boundaries and the middle pin can still move", async () => {
  const [first, middle, last] = await pins();
  const firstLink = continuitySidebarLink(first!);
  firstLink.focus();
  shortcut("Up");
  expect(sidebarThreadTitles()).toStrictEqual(titles);
  expect(firstLink).toHaveFocus();
  const middleLink = continuitySidebarLink(middle!);
  middleLink.focus();
  shortcut("Up");
  await order(raised);
  const end = continuitySidebarLink(last!);
  end.focus();
  shortcut("Down");
  expect(sidebarThreadTitles()).toStrictEqual(raised);
  expect(end).toHaveFocus();
});
test("chat-pin-shortcuts-002 Reordering the open thread keeps its draft and composer focus through both moves", async () => {
  const [, middle] = await pins("Unsent draft");
  click(continuitySidebarLink(middle!));
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + middle);
  });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent("Unsent draft");
  });
  expect(editor).toHaveFocus();
  shortcut("Up");
  await order(raised);
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent("Unsent draft");
  shortcut("Down");
  await order(titles);
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent("Unsent draft");
  expect(location.pathname).toBe("/chats/" + middle);
});
test("chat-pin-shortcuts-009 Moving a pin preserves inline rename until Escape returns focus to that chat", async () => {
  const [, middle] = await pins();
  fireEvent.doubleClick(continuitySidebarLink(middle!));
  const input = await screen.findByRole("textbox", { name: /Rename/i });
  await fill(input, "Uncommitted title");
  shortcut("Up");
  expect(input).toHaveFocus();
  expect(input).toHaveValue("Uncommitted title");
  fireEvent.keyDown(input, { key: "Escape" });
  await order(raised);
  expect(continuitySidebarLink(middle!)).toHaveFocus();
  expect(screen.queryByRole("textbox", { name: /Rename/i })).toBeNull();
});

test("chat-pin-shortcuts-003 Moving the selected pin from the list menu keeps both its location and the menu focus", async () => {
  const [, middle] = await pins();
  click(continuitySidebarLink(middle!));
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + middle);
  });
  const menu = getButtonByName("Open chat list menu");
  menu.focus();
  for (const [direction, expected] of [
    ["Up", raised],
    ["Down", titles],
  ] as const) {
    shortcut(direction);
    await order(expected);
    expect(menu).toHaveFocus();
    expect(location.pathname).toBe("/chats/" + middle);
    expect(continuitySidebarLink(middle!)).toHaveAttribute(
      "aria-current",
      "page",
    );
  }
});
test("chat-pin-shortcuts-008 Reordering from a side conversation retains the main selection and that side's draft", async () => {
  const [main, side] = await pins();
  click(continuitySidebarLink(main!));
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + main);
  });
  fireEvent.click(continuitySidebarLink(side!), { altKey: true });
  const pane = await waitFor(() => {
    const pane = document.querySelector<HTMLElement>(
      `[data-chat-thread-container-id="${side}"]`,
    );
    if (!pane) {
      throw new Error("Side conversation not yet visible");
    }
    return pane;
  });
  const editor = await waitFor(() => {
    const el = pane.querySelector<HTMLElement>('[contenteditable="true"]');
    if (!el) {
      throw new Error("Side composer not mounted");
    }
    return el;
  });
  await fill(editor, "Side pane draft");
  shortcut("Up");
  await order(raised);
  expect(location.pathname).toBe("/chats/" + main);
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent("Side pane draft");
});

test("chat-pin-shortcuts-015 Windows exposes both pin hints and the shortcuts dialog without reordering from outside the chat", async () => {
  context.mocks.browser.platform("Win32");
  context.mocks.browser.userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
  const [, middle] = await pins();
  const menu = chatMenu(middle!);
  click(menu);
  const popup = await screen.findByRole("menu");
  const up = await within(popup).findByText("Move up");
  const down = await within(popup).findByText("Move down");
  expect(up.closest('[role="menuitem"]')).toHaveTextContent("Shift+Alt+↑");
  expect(down.closest('[role="menuitem"]')).toHaveTextContent("Shift+Alt+↓");
  fireEvent.keyDown(popup, { key: "Escape" });
  const editor = await findComposerEditor();
  editor.focus();
  shortcut("Up");
  expect(sidebarThreadTitles()).toStrictEqual(titles);
  fireEvent.keyDown(document.body, { key: "?", code: "Slash", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: /Keyboard shortcuts/i,
  });
  for (const label of ["Pinned", "Move up", "Move down"]) {
    expect(within(help).getByText(label)).toBeVisible();
  }
  fireEvent.keyDown(help, { key: "ArrowDown", altKey: true, shiftKey: true });
  fireEvent.keyDown(help, { key: "Escape" });
  await order(titles);
});

test("Mac menu actions ignore the hidden guide but respect an open search dialog", async () => {
  let select: ((action: DesktopMenuCommand) => void) | undefined;
  let list: "shown" | "hidden" | null = null;
  const applicationMenu: DesktopApplicationMenu = {
    subscribe(run, capabilities) {
      select = (action) => {
        if (action !== "newProject" || capabilities.newProject) {
          run(action);
        }
      };
      return () => {
        select = undefined;
      };
    },
    setChatList(state) {
      list = state;
    },
  };
  vi.stubGlobal("okouDesktop", { ...desktop(), applicationMenu });
  const choose = (action: DesktopMenuCommand) => {
    if (!select) {
      throw new Error("Chat menu is unavailable");
    }
    const run = select;
    act(() => {
      run(action);
    });
  };
  const path =
    completedMarkdownReply(context, "Trip details") + "?view=all#notes";
  await setupPage({ context, path, auth: { user: guideUser } });
  await findAction("button", guideLabel);
  const editor = await findComposerEditor();
  editor.focus();
  expect(list).toBe("shown");
  choose("toggleChatList");
  await expect(findAction("button", "Show chat list")).resolves.toBeVisible();
  expect(list).toBe("hidden");
  click(await findAction("button", "Show chat list"));
  await expect(findAction("button", "Hide chat list")).resolves.toBeVisible();
  expect(list).toBe("shown");

  choose("searchWorkspace");
  const dialog = await screen.findByRole("dialog", {
    name: "Search workspace...",
  });
  choose("newChat");
  fireEvent.keyDown(dialog, { key: "Escape" });
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(location.pathname + location.search + location.hash).toBe(path);
  choose("newChat");
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  choose("newProject");
  const project = await screen.findByRole("dialog", { name: "Create Project" });
  fireEvent.keyDown(project, { key: "Escape" });
  await waitFor(() => {
    expect(project).not.toBeInTheDocument();
  });
  choose("showShortcuts");
  await expect(
    screen.findByRole("dialog", { name: "Keyboard Shortcuts" }),
  ).resolves.toBeInTheDocument();
});

async function openShortcutHelp() {
  fireEvent.keyDown(document.body, { key: "?", code: "Slash", shiftKey: true });
  return within(
    await screen.findByRole("dialog", { name: "Keyboard Shortcuts" }),
  );
}

function macShortcutEnvironment(mode: string) {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  if (mode === "Desktop") {
    desktop();
  } else if (mode === "standalone PWA") {
    context.mocks.browser.matchMedia((query) => {
      return (
        query.includes("min-width") || query === "(display-mode: standalone)"
      );
    });
  }
}

test.each(["Desktop", "standalone PWA"])(
  "%s offers Command-N for chat and Command-Shift-N for project creation",
  async (mode) => {
    macShortcutEnvironment(mode);
    const user = userEvent.setup({ delay: null });
    const path = completedMarkdownReply(context, "Project notes");
    await setupPage({ context, path });
    const editor = await findComposerEditor();
    const chat = await findFastControl("link", /^New chat/);
    expect(chat).toHaveTextContent("⌘N");
    expect(chat).toHaveAttribute(
      "aria-keyshortcuts",
      expect.stringContaining("Meta+N"),
    );
    const create = await findFastControl("button", "Create Project");
    await user.hover(create);
    await expect(
      screen.findByRole("tooltip", { name: "Create Project ⌘⇧N" }),
    ).resolves.toBeInTheDocument();
    await user.click(editor);
    await user.keyboard("{Meta>}{Shift>}n{/Shift}{/Meta}");
    const dialog = await screen.findByRole("dialog", {
      name: "Create Project",
    });
    expect(within(dialog).getByRole("textbox")).toHaveValue("");
    expect(location.pathname).toBe(path);
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    await user.keyboard("{Meta>}n{/Meta}");
    await waitFor(() => {
      expect(location.pathname).toBe("/");
    });
    const help = await openShortcutHelp();
    expect(help.getByText("New chat").parentElement).toHaveTextContent(/⌘N/i);
    expect(help.getByText("Create Project").parentElement).toHaveTextContent(
      /⌘⇧N/i,
    );
  },
);

test("A browser tab leaves both new-window shortcuts to the browser", async () => {
  macShortcutEnvironment("browser tab");
  await setupPage({ context, path: completedMarkdownReply(context, "Notes") });
  const editor = await findComposerEditor();
  for (const shiftKey of [false, true]) {
    expect(
      fireEvent.keyDown(editor, {
        key: "n",
        code: "KeyN",
        metaKey: true,
        shiftKey,
      }),
    ).toBeTruthy();
  }
  const help = await openShortcutHelp();
  expect(help.getByText("New chat").parentElement).toHaveTextContent(/⌘⇧O/i);
  expect(help.queryByText("Create Project")).toBeNull();
});

test.each(["Desktop", "standalone PWA"])(
  "%s lists Command-L and copies the full page link from the composer",
  async (mode) => {
    macShortcutEnvironment(mode);
    const user = userEvent.setup({ delay: null });
    const clipboard = context.mocks.browser.clipboardWriteText();
    const path =
      completedMarkdownReply(context, "Project notes") + "?view=all#notes";
    await setupPage({ context, path });
    const editor = await findComposerEditor();
    await user.click(editor);
    await user.keyboard("{Meta>}l{/Meta}");
    expect(clipboard.writes).toStrictEqual([location.origin + path]);
    expect(editor).toHaveFocus();

    const help = await openShortcutHelp();
    expect(help.getByText("Copy link").parentElement).toHaveTextContent(/⌘L/i);
  },
);

test.each([
  ["Desktop", "new chat"],
  ["standalone PWA", "new chat"],
  ["browser tab", "new chat"],
  ["browser tab", "thread"],
])("%s leaves Command-L alone on the %s page", async (mode, page) => {
  macShortcutEnvironment(mode);
  const clipboard = context.mocks.browser.clipboardWriteText();
  const path =
    page === "thread" ? completedMarkdownReply(context, "Notes") : "/";
  await setupPage({ context, path });
  const editor = await findComposerEditor();
  const allowed = fireEvent.keyDown(editor, {
    key: "l",
    code: "KeyL",
    metaKey: true,
  });
  expect(allowed).toBeTruthy();
  expect(clipboard.writes).toHaveLength(0);

  const help = await openShortcutHelp();
  expect(help.queryByText("Copy link")).not.toBeInTheDocument();
});

test("Desktop does not offer Command-L for a missing chat", async () => {
  macShortcutEnvironment("Desktop");
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openHistory(`/chats/${crypto.randomUUID()}`);
  await screen.findByText("Chat thread not found");
  const allowed = fireEvent.keyDown(document.body, {
    key: "l",
    code: "KeyL",
    metaKey: true,
  });
  expect(allowed).toBeTruthy();
  expect(clipboard.writes).toHaveLength(0);
  const help = await openShortcutHelp();
  expect(help.queryByText("Copy link")).not.toBeInTheDocument();
});

test("Desktop releases Command-L outside a thread and copies the next chat on return", async () => {
  macShortcutEnvironment("Desktop");
  const user = userEvent.setup({ delay: null });
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openHistory(`/chats/${newest.id}`);
  await user.click(await findComposerEditor());
  await user.keyboard("{Meta>}l{/Meta}");
  const first = location.href;
  expect(clipboard.writes).toStrictEqual([first]);

  await user.keyboard("{Meta>}{Shift>}{ArrowUp}{/Shift}{/Meta}");
  await waitFor(() => {
    expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard("{Meta>}l{/Meta}");
  expect(clipboard.writes).toStrictEqual([first]);

  click(await findFastControl("link", "Field notes"));
  await user.click(await findComposerEditor());
  expect(location.pathname).toBe(`/chats/${older.id}`);
  await user.keyboard("{Meta>}l{/Meta}");
  expect(clipboard.writes).toStrictEqual([first, location.href]);
});

test("sidebar-mac-shortcut-001 Command-B collapses the open chat list from the focused composer", async () => {
  context.mocks.browser.platform("MacIntel");
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  await setupPage({
    context,
    path: completedMarkdownReply(context, "Compare the two estimates."),
    auth: { user: guideUser },
  });
  await screen.findByText("Compare the two estimates.");
  await expect(screen.findByLabelText("Chat threads")).resolves.toBeVisible();
  const hide = await findAction("button", "Hide chat list");
  expect(hide).toBeVisible();
  const user = userEvent.setup({ delay: null });
  click(await findAction("button", guideLabel));
  const dialog = await screen.findByRole("dialog", { name: guideLabel });
  await user.keyboard("{Meta>}b{/Meta}");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeVisible();
  });
  expect(hide).toBeVisible();
  const editor = await screen.findByLabelText("Message");
  await user.click(editor);
  expect(editor).toHaveFocus();
  await user.keyboard("{Meta>}b{/Meta}");
  await expect(findAction("button", "Show chat list")).resolves.toBeVisible();
  expect(hide.closest("[inert]")).not.toBeNull();
  const visibleLists = screen
    .queryAllByLabelText("Chat threads")
    .filter((list) => {
      return !list.closest("[inert],[hidden]");
    });
  expect(visibleLists).toHaveLength(0);
});
