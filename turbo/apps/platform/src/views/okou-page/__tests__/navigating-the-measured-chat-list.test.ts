import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { now } from "../../../lib/time.ts";
import { HttpResponse } from "msw";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import {
  chatThreadsContract,
  chatThreadPinContract,
  chatThreadRenameContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { openThreadMenu } from "./sidebar-test-helpers.tsx";
import { chatListThread } from "./chat-list-test-helpers.ts";
import {
  continuityEventRow,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext();
function layout(height: number, notice?: string) {
  let pixels = height;
  vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(
    function (this: HTMLElement) {
      return this.getAttribute("aria-label") === "Chat threads"
        ? notice && document.body.textContent?.includes(notice)
          ? 300
          : pixels
        : 0;
    },
  );
  return (next: number) => {
    pixels = next;
    fireEvent(window, new Event("resize"));
  };
}
function list() {
  return screen.getByTestId("sidebar-chat-threads-virtual-list");
}
function viewport() {
  return screen.getByLabelText("Chat threads");
}
function scrollTo(top: number) {
  const node = viewport();
  node.scrollTop = top;
  fireEvent.scroll(node);
}
function row(title: string) {
  return within(list()).getByText(title);
}
async function current(name: string) {
  await waitFor(() => {
    return expect(document.title).toBe(name + " | Okou");
  });
}
interface Scene {
  workspace?: boolean;
  count?: number;
  projects?: number;
  children?: number;
  open?: boolean;
  height?: number;
  mobile?: boolean;
  filter?: "Unread";
  overflow?: boolean;
  notice?: string;
  unreadCount?: number;
}
async function openHistory({
  workspace = false,
  count = 26,
  projects = 0,
  children = 2,
  open = false,
  height = 180,
  mobile = false,
  filter,
  overflow = false,
  notice,
  unreadCount = filter === "Unread" ? children + 2 : 0,
}: Scene = {}) {
  if (mobile) {
    context.mocks.browser.matchMedia(false);
  }
  const resize = layout(height, notice);
  const groups = Array.from({ length: projects }, (_, i) => {
    return {
      id: "f1500000-0000-4000-a000-" + String(i + 1).padStart(12, "0"),
      name: "Project " + (i + 1),
      createdAt: "2026-08-01T01:00:00Z",
      updatedAt: "2026-08-01T01:00:00Z",
    };
  });
  const group = groups.at(-1);
  const threads = Array.from({ length: count }, (_, i) => {
    const stamp = new Date(Date.UTC(2026, 7, 1) - i * 1000).toISOString();
    return chatListThread(
      i + 1,
      overflow
        ? i === 0
          ? "Release plan"
          : i === count - 1
            ? "Archived context"
            : "Earlier conversation " + i
        : "History " + (i + 1),
      {
        createdAt: stamp,
        updatedAt: stamp,
        sortAt: stamp,
        projectId: group && i < children ? group.id : null,
      },
    );
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 915,
    threads,
  });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: groups,
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  context.mocks.api(projectsContract.events, ({ respond }) => {
    return respond(200, { events: [], hasMore: false });
  });
  if (unreadCount > 0) {
    const unread = threads.slice(0, unreadCount);
    context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
      return respond(200, {
        threads: Object.fromEntries(
          unread.map((t) => {
            return [t.id, "unread" as const];
          }),
        ),
        unreadAt: Object.fromEntries(
          unread.map((t) => {
            return [t.id, t.updatedAt];
          }),
        ),
      });
    });
  }
  await setupPage({
    context,
    ...pageOptions,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: workspace },
    host: notice ? "app.okou.ai" : undefined,
    path: open ? "/chats/" + threads[0]!.id : "/",
  });
  if (filter === "Unread") {
    await within(
      await screen.findByTestId("sidebar-chat-threads-virtual-list"),
    ).findAllByText("Unread");
  }
  if (filter) {
    click(await findFastControl("button", "Open chat list menu"));
    click(
      await within(await screen.findByRole("menu")).findByText(filter, {
        exact: true,
      }),
    );
  }
  await screen.findByTestId("sidebar-chat-threads-virtual-list");
  return { resize, threads };
}
async function shown(title: string) {
  return await waitFor(() => {
    return row(title);
  });
}
async function toggle(title = "Project 1") {
  click(await findFastControl("button", "Show or hide chats in " + title));
}
async function stableHeight(rows: number, height = 36) {
  await waitFor(() => {
    return expect(list()).toHaveStyle({ height: rows * height + "px" });
  });
}
test("sidebar-virtualization-001 A press on the list's empty space leaves it unfocused with a conversation open and after starting a new chat", async () => {
  await openHistory({ count: 32 });
  await shown("History 1");
  click(row("History 1"));
  await current("History 1");
  const user = userEvent.setup({ delay: null });
  await user.click(viewport());
  expect(viewport()).not.toHaveFocus();
  click(await findFastControl("link", /^New chat/));
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  await user.click(viewport());
  expect(viewport()).not.toHaveFocus();
});
test("sidebar-virtualization-002 Adjacent-chat navigation scrolls the list back from History 17 to History 2", async () => {
  await openHistory({ count: 32, open: true });
  await current("History 1");
  scrollTo(16 * 36);
  await shown("History 17");
  fireEvent.keyDown(document, {
    key: "ArrowDown",
    code: "ArrowDown",
    ctrlKey: true,
    shiftKey: true,
  });
  await current("History 2");
  await waitFor(() => {
    return expect(viewport().scrollTop).toBe(36);
  });
});
test("Workspace navigation selects an unmounted neighbor and scrolls it into view", async () => {
  await openHistory({ count: 40, open: true, workspace: true });
  await current("History 1");
  scrollTo(20 * 36);
  await shown("History 21");
  expect(within(list()).queryByText("History 2")).toBeNull();
  await userEvent.keyboard("{Control>}{Shift>}{ArrowDown}{/Shift}{/Control}");
  await current("History 2");
  await shown("History 2");
  expect(viewport().scrollTop).toBe(36);
});

async function openLinkedChats({
  workspace = false,
  draft,
}: {
  workspace?: boolean;
  draft?: Promise<void>;
} = {}) {
  layout(180);
  const launch = project("Launch");
  const planning = chatListThread(32, "Planning", { projectId: launch.id });
  const archived = chatListThread(31, "Archived plan", {
    projectId: launch.id,
    archived: true,
  });
  const source = chatListThread(30, "Summary");
  const older = chatListThread(1, "Early notes");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 916,
    beforeDraftResponse: async (id) => {
      if (id === older.id) {
        await draft;
      }
    },
    threads: [
      planning,
      archived,
      source,
      ...Array.from({ length: 24 }, (_, i) => {
        return chatListThread(29 - i, "Update " + i);
      }),
      older,
    ],
    chatEventRows: [
      continuityEventRow(916, 1, source.id, "output.message", {
        runId: crypto.randomUUID(),
        payload: {
          content: `[Plan](/chats/${planning.id}) [History](/chats/${older.id}?view=compact#notes?tab=files) [Archive](/chats/${archived.id})`,
        },
      }),
    ],
  });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [launch],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  await setupPage({
    context,
    ...pageOptions,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: workspace },
    path: "/chats/" + source.id,
  });
  await shown("Summary");
}

test("A chat link reopens a manually folded Project and reveals its selected chat above the viewport", async () => {
  await openLinkedChats();
  await toggle("Launch");
  await shown("Planning");
  await toggle("Launch");
  await stableHeight(27);
  scrollTo(18 * 36);
  await shown("Update 16");
  click(await screen.findByLabelText("Open chat Plan"));
  await current("Planning");
  await waitFor(() => {
    expect(row("Planning").closest("a")).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(viewport().scrollTop).toBeLessThanOrEqual(36);
  });
  expect(row("Launch").closest("button")).toHaveAttribute(
    "aria-expanded",
    "true",
  );
});

test("A chat link reveals a distant chat while its draft loads and keeps the linked location", async () => {
  const draft = context.mocks.deferred<void>();
  await openLinkedChats({ draft: draft.promise });
  click(await screen.findByLabelText("Open chat History"));
  try {
    await waitFor(() => {
      expect(row("Early notes").closest("a")).toHaveAttribute(
        "aria-current",
        "page",
      );
      expect(
        viewport().scrollTop + viewport().clientHeight,
      ).toBeGreaterThanOrEqual(27 * 36);
    });
    expect(location.search + location.hash).toBe(
      "?view=compact#notes?tab=files",
    );
  } finally {
    draft.resolve();
  }
  await current("Early notes");
});

test("A chat link opens an archived chat without disturbing the Unarchived list", async () => {
  await openLinkedChats();
  click(await screen.findByLabelText("Open chat Archive"));
  await current("Archived plan");
  click(await findFastControl("button", "Open chat list menu"));
  const menu = await screen.findByRole("menu");
  expect(
    within(menu).getByText("Unarchived").closest('[role="menuitemradio"]'),
  ).toHaveAttribute("aria-checked", "true");
  expect(row("Launch").closest("button")).toHaveAttribute(
    "aria-expanded",
    "false",
  );
  expect(viewport().scrollTop).toBe(0);
});

test("A chat link reveals the hidden sidebar and the archived Project chat when All is selected", async () => {
  await openLinkedChats();
  click(await findFastControl("button", "Open chat list menu"));
  click(within(await screen.findByRole("menu")).getByText("All"));
  await screen.findByText("All");
  click(await findFastControl("button", "Hide chat list"));
  await findFastControl("button", "Show chat list");
  click(await screen.findByLabelText("Open chat Archive"));
  await current("Archived plan");
  await findFastControl("button", "Hide chat list");
  expect((await shown("Archived plan")).closest("a")).toHaveAttribute(
    "aria-current",
    "page",
  );
});

test("A chat link returns the workspace sidebar to chats from another directory", async () => {
  await openLinkedChats({ workspace: true });
  click(await findFastControl("button", "Device"));
  await screen.findByPlaceholderText("Search devices");
  click(await screen.findByLabelText("Open chat Plan"));
  await current("Planning");
  expect((await shown("Planning")).closest("a")).toHaveAttribute(
    "aria-current",
    "page",
  );
});

test("Workspace arrows open a Project and skip its folded chats", async () => {
  await openHistory({ projects: 1, workspace: true });
  const user = userEvent.setup({ delay: null });
  const down = "{Control>}{Shift>}{ArrowDown}{/Shift}{/Control}";
  await user.keyboard(down);
  await waitFor(() => {
    expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard(down);
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/projects\//u);
  });
  await user.keyboard(down);
  await current("History 3");
  await user.keyboard("{Control>}{Shift>}{ArrowUp}{/Shift}{/Control}");
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/projects\//u);
  });
  await toggle();
  await shown("History 1");
  await user.keyboard(down);
  await current("History 1");
});

test("Scrolling an edited row out of the list saves its title while Escape discards the next edit", async () => {
  const { threads } = await openHistory({ count: 40, open: true });
  const saved = context.mocks.deferred<{ id: string; title: string }>();
  context.mocks.api(
    chatThreadRenameContract.rename,
    ({ params, body, respond }) => {
      saved.resolve({ id: params.id, title: body.title });
      return respond(204);
    },
  );
  const user = userEvent.setup({ delay: null });
  await user.dblClick(await findFastControl("link", "History 1"));
  const field = await screen.findByRole("textbox", { name: "Rename chat" });
  await fill(field, "Trip notes");
  scrollTo(30 * 36);
  await shown("History 31");
  expect(field).not.toBeInTheDocument();
  await expect(saved.promise).resolves.toStrictEqual({
    id: threads[0]!.id,
    title: "Trip notes",
  });
  scrollTo(0);
  await user.dblClick(await findFastControl("link", "Trip notes"));
  await fill(
    await screen.findByRole("textbox", { name: "Rename chat" }),
    "Discard this title",
  );
  await user.keyboard("{Escape}");
  scrollTo(30 * 36);
  await shown("History 31");
  scrollTo(0);
  await expect(shown("Trip notes")).resolves.toBeInTheDocument();
  expect(within(list()).queryByText("Discard this title")).toBeNull();
});
test("sidebar-chat-history-001 Scrolling the overflow reveals Archived context and moves Release plan out of the chat list", async () => {
  await openHistory({ count: 32, overflow: true });
  await shown("Release plan");
  scrollTo(27 * 36);
  await shown("Archived context");
  expect(within(list()).queryByText("Release plan")).toBeNull();
});
test("sidebar-virtualization-024 A resized chat viewport redraws its visible range and keeps that range while opening History 2", async () => {
  const { resize } = await openHistory({
    count: 40,
    open: true,
    height: 612,
  });
  await current("History 1");
  const rows = () => {
    return within(list()).getAllByTestId("sidebar-chat-thread-virtual-row");
  };
  await waitFor(() => {
    return expect(rows()).toHaveLength(25);
  });
  resize(900);
  await waitFor(() => {
    return expect(rows()).toHaveLength(33);
  });
  resize(360);
  await waitFor(() => {
    return expect(rows()).toHaveLength(18);
  });
  click(row("History 2"));
  await current("History 2");
  expect(rows()).toHaveLength(18);
  expect(row("History 2").closest("a")).toHaveAttribute("aria-current", "page");
});
test("sidebar-virtualization-003 Expanding the last Project reveals both chats and the list remains navigable after collapsing", async () => {
  await openHistory({ count: 32, projects: 17 });
  scrollTo(16 * 36);
  await toggle("Project 17");
  await shown("History 2");
  expect(row("History 1")).toBeVisible();
  await toggle("Project 17");
  await waitFor(() => {
    return expect(within(list()).queryByText("History 1")).toBeNull();
  });
  expect(within(list()).queryByText("History 2")).toBeNull();
  expect(row("History 3")).toBeVisible();
  await toggle("Project 17");
  click(await shown("History 1"));
  await current("History 1");
});
test("sidebar-virtualization-004 A two-chat Project adds exactly two row heights and its neighbor remains navigable during collapse", async () => {
  await openHistory({ projects: 1 });
  await stableHeight(25);
  await toggle();
  await stableHeight(27);
  await shown("History 2");
  await toggle();
  await waitFor(() => {
    return expect(list()).toHaveAttribute(
      "data-project-fold-state",
      "prepared",
    );
  });
  click(row("History 3"));
  await current("History 3");
  await stableHeight(25);
  expect(within(list()).queryByText("History 1")).toBeNull();
});
test("sidebar-virtualization-006 Reopening before the first collapse frame keeps both children usable", async () => {
  await openHistory({ projects: 1 });
  await toggle();
  await stableHeight(27);
  await toggle();
  await waitFor(() => {
    return expect(list()).toHaveAttribute(
      "data-project-fold-state",
      "prepared",
    );
  });
  await toggle();
  click(await shown("History 1"));
  await current("History 1");
});
test("Cancelling a collapse with the wheel leaves the project ready to expand again", async () => {
  await openHistory({ projects: 1 });
  await toggle();
  await stableHeight(27);
  await toggle();
  await waitFor(() => {
    expect(list()).toHaveAttribute("data-project-fold-state", "prepared");
  });
  fireEvent.wheel(viewport(), { deltaY: 36 });
  await stableHeight(25);
  expect(list()).not.toHaveAttribute("data-project-fold-state");
  expect(within(list()).queryByText("History 1")).toBeNull();
  await toggle();
  await stableHeight(27);
  click(row("History 1"));
  await current("History 1");
});
test("sidebar-virtualization-011 A touch movement before the reveal frame ends mobile motion at the full height", async () => {
  await openHistory({ projects: 1, mobile: true });
  await stableHeight(25, 60);
  await toggle();
  await waitFor(() => {
    return expect(list()).toHaveAttribute(
      "data-project-fold-state",
      "prepared",
    );
  });
  fireEvent.touchMove(viewport());
  await stableHeight(27, 60);
  expect(list()).not.toHaveAttribute("data-project-fold-state");
  click(await shown("History 1"));
  await current("History 1");
});
test("sidebar-virtualization-019 Returning from a conversation during mobile expansion restores the expanded Project without motion", async () => {
  await openHistory({ projects: 1, mobile: true });
  await toggle();
  await waitFor(() => {
    return expect(list()).toHaveAttribute(
      "data-project-fold-state",
      "prepared",
    );
  });
  click(row("History 3"));
  await current("History 3");
  expect(screen.queryByTestId("sidebar-chat-threads-virtual-list")).toBeNull();
  window.history.back();
  await screen.findByTestId("sidebar-chat-threads-virtual-list");
  await shown("History 1");
  await stableHeight(27, 60);
  expect(list()).not.toHaveAttribute("data-project-fold-state");
});
test("sidebar-virtualization-023 Collapsing at the expanded bottom immediately returns the 19-row list and keeps the next chat visible", async () => {
  await openHistory({ count: 4, projects: 17, height: 5 * 36 });
  scrollTo(14 * 36);
  await toggle("Project 17");
  await stableHeight(21);
  scrollTo(16 * 36);
  await shown("History 1");
  await toggle("Project 17");
  await stableHeight(19);
  expect(within(list()).queryByText("History 1")).toBeNull();
  expect(row("History 3")).toBeVisible();
});
test("sidebar-virtualization-018 A large Project keeps a bounded set of rows mounted across both ends and collapse", async () => {
  await openHistory({
    projects: 1,
    count: 124,
    children: 100,
    height: 180,
  });
  await stableHeight(25);
  const observed: number[] = [];
  const record = () => {
    return observed.push(
      list().querySelectorAll('[data-testid="sidebar-chat-thread-virtual-row"]')
        .length,
    );
  };
  const changes = new MutationObserver(record);
  changes.observe(list(), { subtree: true, childList: true });
  try {
    record();
    await toggle();
    await shown("History 1");
    fireEvent.wheel(viewport(), { deltaY: 40 });
    await stableHeight(125);
    scrollTo(99 * 36);
    await shown("History 100");
    record();
    scrollTo(0);
    await shown("History 1");
    await toggle();
    await stableHeight(25);
    expect(within(list()).queryByText("History 1")).toBeNull();
    record();
    expect(Math.max(...observed)).toBeLessThanOrEqual(68);
  } finally {
    changes.disconnect();
  }
});
test("sidebar-virtualization-022 The mobile unread footer occupies one row throughout touch cancellation and disappears when all chats are shown", async () => {
  await openHistory({ projects: 1, filter: "Unread", count: 5, mobile: true });
  await stableHeight(4, 60);
  const show = await findFastControl("button", "Show all chats");
  expect(list()).toContainElement(show);
  await toggle();
  await shown("History 1");
  fireEvent.touchMove(viewport());
  await stableHeight(6, 60);
  await toggle();
  fireEvent.touchMove(viewport());
  await stableHeight(4, 60);
  click(show);
  await shown("History 3");
  expect(screen.queryByText("Show all chats")).toBeNull();
});
test("sidebar-virtualization-031 A delayed service incident shrinks the mobile chat viewport and dismissing it restores twenty rows", async () => {
  const notice = "Limited chat service",
    release = context.mocks.deferred<void>(),
    reading = context.mocks.deferred<void>();
  context.mocks.http.get(
    "https://static.okou.io/service-status/v1.json",
    async () => {
      if (!reading.settled()) {
        reading.resolve();
      }
      await release.promise;
      return HttpResponse.json({
        checkedAt: now(),
        summary: {
          page: { url: "https://status.okou.ai", status: "HASISSUES" },
          activeMaintenances: [],
          activeIncidents: [
            { id: "test-interruption", name: notice, status: "INVESTIGATING" },
          ],
        },
      });
    },
  );
  try {
    await openHistory({ mobile: true, height: 720, notice });
    await reading.promise;
    const count = () => {
      return within(list()).getAllByTestId("sidebar-chat-thread-virtual-row")
        .length;
    };
    await waitFor(() => {
      return expect(count()).toBe(20);
    });
    release.resolve();
    await screen.findByText(notice);
    await waitFor(() => {
      return expect(count()).toBe(13);
    });
    click(await findFastControl("button", /Dismiss/));
    await waitFor(() => {
      return expect(count()).toBe(20);
    });
    expect(screen.queryByText(notice)).toBeNull();
  } finally {
    if (!release.settled()) {
      release.resolve();
    }
  }
});
test("sidebar-virtualization-026 Pinning a chat after scrolling moves it to the top and preserves its neighbor's unread status", async () => {
  context.mocks.api(chatThreadPinContract.pin, ({ respond }) => {
    return respond(204);
  });
  await openHistory({ count: 48, unreadCount: 2 });
  await shown("History 3");
  expect(row("History 1")).toAppearBefore(row("History 3"));
  scrollTo(40 * 36);
  await shown("History 41");
  scrollTo(0);
  await shown("History 3");
  openThreadMenu("History 3");
  click(await screen.findByText("Pin"));
  await waitFor(() => {
    return expect(within(list()).getAllByText(/^History \d+$/)[0]).toBe(
      row("History 3"),
    );
  });
  expect(row("History 2").closest("a")).toHaveAccessibleName(/Unread/);
});
test("sidebar-virtualization-008 Reversing a running fold begins at its measured child height and leaves the restored conversation usable", async () => {
  await openHistory({ projects: 1 });
  await toggle();
  await stableHeight(27);
  const node = list();
  const finish = context.mocks.deferred<void>();
  const previous = node.getAnimations;
  try {
    Object.defineProperty(node, "getAnimations", {
      configurable: true,
      value: () => {
        return [
          {
            transitionProperty: "--okou-project-fold-height",
            finished: finish.promise,
          },
        ];
      },
    });
    await toggle();
    await waitFor(() => {
      return expect(node).toHaveAttribute("data-project-fold-state", "running");
    });
    const content = node.querySelector<HTMLElement>(
      "[data-project-children-id]",
    )!;
    vi.spyOn(content, "getBoundingClientRect").mockReturnValue(
      new DOMRect(0, 0, 200, 28),
    );
    await toggle();
    await waitFor(() => {
      return expect(
        node.style.getPropertyValue("--okou-project-fold-height"),
      ).toBe("28px");
    });
    expect(row("History 1")).toBeVisible();
    finish.resolve();
    await stableHeight(27);
    click(row("History 1"));
    await current("History 1");
  } finally {
    if (!finish.settled()) {
      finish.resolve();
    }
    Object.defineProperty(node, "getAnimations", {
      configurable: true,
      value: previous,
    });
  }
});

test("Pending mobile styles hold back sidebar rows while the last conversation is searchable", async () => {
  const css = context.mocks.deferred<"loaded">();
  const previous = window.__mainStylesheetLoaded;
  window.__mainStylesheetLoaded = css.promise;
  context.signal.addEventListener(
    "abort",
    () => {
      if (previous !== undefined) {
        window.__mainStylesheetLoaded = previous;
      } else {
        delete window.__mainStylesheetLoaded;
      }
    },
    { once: true },
  );
  context.mocks.browser.matchMedia((media) => {
    return media === "(display-mode: standalone)";
  });
  const count = 24;
  const conversations = Array.from({ length: count }, (_, index) => {
    const time = new Date(Date.UTC(2026, 9, 14) - index * 60_000).toISOString();
    return chatListThread(
      index + 1,
      index === count - 1 ? "Field journal" : "Voyage " + index,
      { updatedAt: time, sortAt: time, createdAt: time },
    );
  });
  const fixture = installContinuityWorkspace(context, {
    caseId: 915,
    threads: conversations,
  });
  vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(
    function (this: HTMLElement) {
      if (this.getAttribute("aria-label") !== "Chat threads") {
        return 0;
      }
      return css.settled() ? 300 : count * 60;
    },
  );
  const startup = await startPage({
    context,
    ...fixture.pageOptions,
    path: "/",
  });
  try {
    click(await screen.findByLabelText("Search workspace"));
    const picker = within(await screen.findByRole("dialog"));
    await fill(picker.getByRole("combobox"), "journal");
    await expect(picker.findByText("Field journal")).resolves.toBeVisible();
    expect(
      screen.queryAllByTestId("sidebar-chat-thread-virtual-row"),
    ).toHaveLength(0);
    fireEvent.keyDown(picker.getByRole("combobox"), { key: "Escape" });
  } finally {
    css.resolve("loaded");
    await startup.ready;
  }
  await expect(shown("Voyage 0")).resolves.toBeVisible();
  expect(
    within(list()).getAllByTestId("sidebar-chat-thread-virtual-row"),
  ).toHaveLength(13);
});
