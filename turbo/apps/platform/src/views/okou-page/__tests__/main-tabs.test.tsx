import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import {
  act,
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import type {
  DesktopApplicationMenu,
  DesktopMenuCommand,
} from "../../../lib/desktop-menu.ts";
import { mockNow } from "../../../lib/time.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuitySidebarLink,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  createChatRunFixtures,
  findEnabledButton,
} from "./chat-run-test-fixtures.ts";
import { mockSidebarThreadStory } from "./sidebar-test-helpers.tsx";

const context = testContext();
const launch = chatListThread(33, "Launch plan");
const notes = chatListThread(32, "Release notes");
const launchPath = "/chats/" + launch.id;
const notesPath = "/chats/" + notes.id;

function workspace(path: string, enabled = true) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const threads = [launch, notes];
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 934,
    threads,
  });
  mockSidebarThreadStory(context, threads);
  return {
    context,
    path,
    ...pageOptions,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: enabled },
  };
}

function tab(name: string) {
  return findFastControl("tab", name);
}

async function addTab() {
  click(await findFastControl("button", "New tab"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(queryFastControl("tab", "Home")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
}

test("A new tab opens Home and the next chat replaces just that tab", async () => {
  await setupPage(workspace(launchPath));
  expect(screen.queryByRole("tablist", { name: "Main tabs" })).toBeNull();
  await fill(await findComposerEditor(), "Check the notes");
  await addTab();
  click(continuitySidebarLink(notes.id));
  await expect(tab("Release notes")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(queryFastControl("tab", "Home")).toBeNull();
  click(await tab("Launch plan"));
  await waitFor(() => {
    expect(location.pathname).toBe(launchPath);
    expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Check the notes",
    );
  });
  click(continuitySidebarLink(notes.id));
  await waitFor(() => {
    return expect(queryFastControl("tab", "Release notes")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  click(await findFastControl("button", "Close Launch plan"));
  await waitFor(() => {
    return expect(
      screen.queryByRole("tablist", { name: "Main tabs" }),
    ).toBeNull();
  });
  expect(location.pathname).toBe(notesPath);
});

test("A running chat keeps its indicator in a background tab until its unread result is opened", async () => {
  const options = workspace(launchPath);
  let running = true;
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(
      200,
      running
        ? {
            threads: { [launch.id]: "active" },
            unreadAt: {},
          }
        : {
            threads: { [launch.id]: "unread" },
            unreadAt: { [launch.id]: "2026-12-30T10:00:00Z" },
          },
    );
  });
  await setupPage(options);
  const icon = await findFastControl("button", "Change icon");
  await waitFor(() => {
    expect(icon).toHaveAccessibleDescription("Running");
  });

  await addTab();
  const background = await tab("Launch plan");
  await waitFor(() => {
    expect(background).toHaveAccessibleDescription("Running");
  });

  running = false;
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  await waitFor(() => {
    expect(background).toHaveAccessibleDescription("Unread");
  });

  click(background);
  await waitFor(() => {
    expect(background).toHaveAttribute("aria-selected", "true");
    expect(background).not.toHaveAccessibleDescription("Unread");
  });
});

test("Double-clicking the selected label edits the newly selected chat", async () => {
  await setupPage(workspace(launchPath));
  await addTab();
  click(continuitySidebarLink(notes.id));
  await tab("Release notes");
  click(await tab("Launch plan"));
  await waitFor(() => {
    expect(queryFastControl("tab", "Release notes")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });
  click(await tab("Release notes"));
  await waitFor(() => {
    expect(queryFastControl("tab", "Release notes")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  const user = userEvent.setup({ delay: null });
  await user.dblClick(
    within(await tab("Release notes")).getByText("Release notes"),
  );
  const dialog = await screen.findByRole("dialog", { name: "Rename chat" });
  expect(within(dialog).getByRole("textbox")).toHaveValue("Release notes");
});

test("Sharing keeps the chat tab visible and browser history selects the current page", async () => {
  await setupPage(workspace(launchPath));
  await addTab();
  click(await tab("Launch plan"));
  await findComposerEditor();
  click(await findFastControl("button", "Share messages"));
  await findFastControl("button", "Create link");
  expect(queryFastControl("tab", "Launch plan")).toBeVisible();
  expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
    "aria-selected",
    "true",
  );
  window.history.back();
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(queryFastControl("tab", "Home")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });
  window.history.forward();
  await waitFor(() => {
    expect(location.pathname).toBe(launchPath);
    expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(queryFastControl("tab", "Home")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });
});

test("Two Home tabs keep distinct slots even with the same URL", async () => {
  await setupPage(workspace("/"));
  click(await findFastControl("button", "New tab"));
  function tabs() {
    return queryAllByRoleFast(
      "tab",
      screen.getByRole("tablist", { name: "Main tabs" }),
    );
  }
  await waitFor(() => {
    expect(tabs()[1]).toHaveAttribute("aria-selected", "true");
  });
  click(tabs()[0]);
  await waitFor(() => {
    const [first, second] = tabs();
    expect(first).toHaveAttribute("aria-selected", "true");
    expect(second).toHaveAttribute("aria-selected", "false");
  });
  click(continuitySidebarLink(notes.id));
  await tab("Release notes");
  const [first, second] = tabs();
  expect(first).toHaveAccessibleName("Release notes");
  expect(first).toHaveAttribute("aria-selected", "true");
  expect(second).toHaveAccessibleName("Home");
});

test("Command-Shift brackets cycle main tabs in order and restore the chat draft", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await setupPage(workspace(launchPath));
  const previous = { key: "{", metaKey: true, shiftKey: true };
  const next = { key: "}", metaKey: true, shiftKey: true };
  await fill(await findComposerEditor(), "Check the notes");
  await addTab();
  click(continuitySidebarLink(notes.id));
  await tab("Release notes");
  await addTab();

  fireEvent.keyDown(await findComposerEditor(), next);
  await waitFor(() => {
    expect(location.pathname).toBe(launchPath);
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Check the notes",
    );
  });
  fireEvent.keyDown(document, previous);
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  fireEvent.keyDown(document, previous);
  await waitFor(() => {
    expect(location.pathname).toBe(notesPath);
    expect(queryFastControl("tab", "Release notes")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  fireEvent.keyDown(document, next);
  await waitFor(() => {
    expect(queryFastControl("tab", "Home")).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
});

function projectWorkspace(panel = "") {
  const projectId = "77777777-0000-4000-8000-000000000031";
  const path = "/projects/" + projectId;
  const options = workspace(path + panel);
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [
        {
          id: projectId,
          name: "Apollo",
          createdAt: "2026-06-02T11:30:00Z",
          updatedAt: "2026-06-02T11:30:00Z",
        },
      ],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  return { options, path };
}

test("A tab opened after an interrupted save survives reload", async () => {
  const options = workspace(launchPath);
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  const interrupted = context.mocks.deferred<void>();
  const transaction = IDBDatabase.prototype.transaction;
  vi.spyOn(IDBDatabase.prototype, "transaction").mockImplementation(function (
    this: IDBDatabase,
    ...args
  ) {
    const tx = transaction.apply(this, args);
    if (
      this.name === "okou-main-tabs" &&
      tx.mode === "readwrite" &&
      !interrupted.settled()
    ) {
      queueMicrotask(() => {
        tx.abort();
        interrupted.resolve();
      });
    }
    return tx;
  });
  await setupPage({ ...options, context: first });
  await interrupted.promise;
  await addTab();
  first.dispose();
  cleanup();

  await setupPage(options);
  await expect(tab("Home")).resolves.toHaveAttribute("aria-selected", "false");
  expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
    "aria-selected",
    "true",
  );
});

test("A Project survives a reload and closing Home restores the Project while the same chat stays open in the panel", async () => {
  const panel = `?pnl_type=chat&pnl_threadId=${notes.id}`;
  const { options, path } = projectWorkspace(panel);
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  await setupPage({ ...options, context: first });
  await addTab();
  await tab("Apollo");
  expect(location.search).toBe(panel);
  first.dispose();
  cleanup();
  await setupPage({ ...options, path: "/" + panel });
  await tab("Apollo");
  fireEvent.keyDown(await tab("Home"), { key: "Delete" });
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(path + panel);
    expect(screen.getByTestId("chat-thread-sidebar-pane")).toHaveTextContent(
      "Release notes",
    );
    expect(screen.queryByRole("tablist", { name: "Main tabs" })).toBeNull();
  });
});

function desktopCloseMenu() {
  let run: ((action: DesktopMenuCommand) => void) | undefined;
  let canCloseTab = false;
  const applicationMenu: DesktopApplicationMenu = {
    subscribe(listener) {
      run = listener;
      return () => {
        run = undefined;
      };
    },
    setChatList: vi.fn<DesktopApplicationMenu["setChatList"]>(),
    setCanCloseTab(enabled) {
      canCloseTab = enabled;
    },
  };
  vi.stubGlobal("okouDesktop", { ...desktop(), applicationMenu });
  return {
    close() {
      if (!run || !canCloseTab) {
        throw new Error("Close Tab is unavailable");
      }
      const select = run;
      act(() => {
        select("closeTab");
      });
    },
    get canCloseTab() {
      return canCloseTab;
    },
  };
}

test("Command-W selects the next tab, then the previous one, and leaves only Home for Close Window", async () => {
  const menu = desktopCloseMenu();
  const { options, path } = projectWorkspace();
  await setupPage(options);
  await addTab();
  click(continuitySidebarLink(launch.id));
  await tab("Launch plan");
  await addTab();
  click(await tab("Launch plan"));
  await waitFor(() => {
    expect(location.pathname).toBe(launchPath);
  });
  menu.close();
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(queryFastControl("tab", "Home")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(queryFastControl("tab", "Launch plan")).toBeNull();
  });
  menu.close();
  await waitFor(() => {
    expect(location.pathname).toBe(path);
    expect(screen.queryByRole("tablist", { name: "Main tabs" })).toBeNull();
  });
  menu.close();
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(menu.canCloseTab).toBeFalsy();
  });
  fireEvent.contextMenu(await findFastControl("button", "New tab"));
  click(await findFastControl("menuitem", "Reopen closed tab"));
  await expect(tab("Apollo")).resolves.toHaveAttribute("aria-selected", "true");
  expect(location.pathname).toBe(path);
});

test("Command-W closes a second Home tab without changing the URL or closing the window", async () => {
  const menu = desktopCloseMenu();
  await setupPage(workspace("/"));
  click(await findFastControl("button", "New tab"));
  const strip = await screen.findByRole("tablist", { name: "Main tabs" });
  expect(queryAllByRoleFast("tab", strip)).toHaveLength(2);
  menu.close();
  await waitFor(() => {
    expect(strip).not.toBeInTheDocument();
    expect(menu.canCloseTab).toBeFalsy();
  });
  expect(location.pathname).toBe("/");
});

test("Dragging a chat changes the order restored on the next visit", async () => {
  const options = workspace(launchPath);
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  await setupPage({ ...options, context: first });
  await addTab();
  click(continuitySidebarLink(notes.id));
  const source = await tab("Release notes");
  const target = await tab("Launch plan");
  const dataTransfer = new DataTransfer();
  fireEvent.dragStart(source, { dataTransfer });
  fireEvent.dragOver(target, { dataTransfer });
  fireEvent.drop(target, { dataTransfer });
  const checkOrder = () => {
    const strip = screen.getByRole("tablist", { name: "Main tabs" });
    expect(
      queryAllByRoleFast("tab", strip).map((el) => {
        return el.getAttribute("aria-label");
      }),
    ).toStrictEqual(["Release notes", "Launch plan"]);
  };
  await waitFor(checkOrder);
  first.dispose();
  cleanup();
  await setupPage(options);
  await waitFor(checkOrder);
  expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
    "aria-selected",
    "true",
  );
});

test("Home keeps the offer and rewards below the tabs while progress loads", async () => {
  mockNow(new Date("2026-12-26T00:00:00Z"), context.signal);
  const progress = createDeferredPromise<void>(context.signal);
  context.mocks.api(getStartedContract.progress, async ({ respond }) => {
    await progress.promise;
    return respond(200, { completed: 3, total: 6 });
  });
  await setupPage(workspace("/"));
  const header = (await findFastControl("button", "New tab")).closest("header");
  expect(header).toBeInTheDocument();
  expect(header).not.toContainElement(screen.getByText("Holiday"));
  expect(header).not.toContainElement(screen.getByText("Get more credits"));

  progress.resolve();
  const entry = await screen.findByTestId("get-started-entry");
  expect(entry).toHaveTextContent("3/6");
  expect(header).not.toContainElement(entry);
});

test("Without workspace mode Home keeps the offer and rewards in the header", async () => {
  mockNow(new Date("2026-12-26T00:00:00Z"), context.signal);
  await setupPage(workspace("/", false));
  const entry = await screen.findByTestId("get-started-entry");
  expect(entry.closest("header")).toContainElement(screen.getByText("Holiday"));
});

test("Without workspace mode the current conversation keeps its original header", async () => {
  await setupPage(workspace(launchPath, false));
  await screen.findByTestId("chat-thread-header-title");
  expect(queryFastControl("button", "New tab")).toBeNull();
});

test.each([
  ["Macintosh", { metaKey: true }],
  ["Windows", { ctrlKey: true }],
] as const)(
  "The primary modifier on %s opens a second chat and reuses it on the next visit",
  async (platform, modifier) => {
    context.mocks.browser.userAgent(`Mozilla/5.0 (${platform})`);
    await setupPage(workspace(launchPath));
    await findComposerEditor();
    fireEvent.click(continuitySidebarLink(notes.id), modifier);
    await tab("Launch plan");
    await tab("Release notes");
    expect(location.pathname).toBe(notesPath);
    fireEvent.click(continuitySidebarLink(launch.id), modifier);
    await waitFor(() => {
      expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
        "aria-selected",
        "true",
      );
    });
    expect(
      queryAllByRoleFast(
        "tab",
        screen.getByRole("tablist", { name: "Main tabs" }),
      ),
    ).toHaveLength(2);
  },
);

test("A plain sidebar click replaces a chat with an unsent draft and returning restores it", async () => {
  await setupPage(workspace(launchPath));
  await fill(await findComposerEditor(), "Follow up");
  click(continuitySidebarLink(notes.id));
  await waitFor(() => {
    expect(location.pathname).toBe(notesPath);
  });
  await addTab();
  await tab("Release notes");
  expect(queryFastControl("tab", "Launch plan")).toBeNull();
  click(continuitySidebarLink(launch.id));
  await waitFor(() => {
    expect(location.pathname).toBe(launchPath);
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Follow up",
    );
  });
});

test("Sending from Home opens the new conversation in that same slot", async () => {
  createChatRunFixtures(context).installRunChat();
  await setupPage(workspace(launchPath));
  await addTab();
  await fill(await findComposerEditor(), "Show me the launch checklist");
  click(await findEnabledButton("Send"));
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/chats\//);
    expect(location.pathname).not.toBe(launchPath);
    expect(queryFastControl("tab", "Home")).toBeNull();
    expect(queryFastControl("tab", "Launch plan")).toHaveAttribute(
      "aria-selected",
      "false",
    );
    expect(
      queryAllByRoleFast(
        "tab",
        screen.getByRole("tablist", { name: "Main tabs" }),
      ),
    ).toHaveLength(2);
  });
  await expect(
    screen.findByTestId("chat-thread-header-title"),
  ).resolves.toHaveTextContent("New chat");
});

test("Returning to desktop after a mobile load restores saved tabs without another navigation", async () => {
  const options = workspace(launchPath);
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  await setupPage({ ...options, context: first });
  await addTab();
  first.dispose();
  cleanup();

  const viewport = context.mocks.browser.matchMedia(() => {
    return false;
  });
  await setupPage(options);
  await findComposerEditor();
  expect(queryFastControl("button", "New tab")).toBeNull();
  act(() => {
    viewport.setMatches((query) => {
      return query.includes("min-width");
    });
  });
  await expect(tab("Launch plan")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  await tab("Home");
  expect(location.pathname).toBe(launchPath);
});

test("A saved chat that no longer exists can still be closed", async () => {
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  const options = workspace(launchPath);
  await setupPage({ ...options, context: first });
  await addTab();
  first.dispose();
  cleanup();
  const second = installContinuityWorkspace(context, {
    caseId: 934,
    threads: [notes],
  });
  mockSidebarThreadStory(context, [notes]);
  await setupPage({ ...options, ...second.pageOptions, path: "/" });
  const list = await screen.findByRole("tablist", { name: "Main tabs" });
  click(queryAllByRoleFast("tab", list)[0]);
  await screen.findByText("Chat thread not found");
  click(await tab("Home"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
});

test("Right-clicking the header restores the most recently closed chat", async () => {
  await setupPage(workspace(launchPath));
  await addTab();
  click(await findFastControl("button", "Close Launch plan"));
  await waitFor(() => {
    expect(queryFastControl("tab", "Launch plan")).toBeNull();
  });
  fireEvent.contextMenu(await findFastControl("button", "New tab"));
  click(await findFastControl("menuitem", "Reopen closed tab"));
  await expect(tab("Launch plan")).resolves.toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(location.pathname).toBe(launchPath);
});

test("The same user opening a different organization starts with its own tabs", async () => {
  const options = workspace(launchPath);
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  await setupPage({ ...options, context: first });
  await addTab();
  first.dispose();
  cleanup();
  const other = { id: "other-org", name: "Other organization" };
  await setupPage({
    ...options,
    path: notesPath,
    auth: {
      ...options.auth,
      organization: { activeOrg: other, memberships: [{ id: other.id }] },
    },
  });
  await addTab();
  expect(queryFastControl("tab", "Launch plan")).toBeNull();
  expect(queryFastControl("tab", "Release notes")).toBeInTheDocument();
});
