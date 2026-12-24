import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import {
  projectsContract,
  type Project,
} from "@okouai/api-contracts/contracts/projects";
import {
  chatListEvent,
  chatListThread,
  chatListAuth,
  cachedChatListEvents,
  installActiveChatBoundaries,
  installChatListStream,
} from "./chat-list-test-helpers.ts";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { sendText } from "./chat-run-test-fixtures.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import type { ProjectEvent } from "@okouai/api-contracts/validators/projects";
import { mockNow } from "../../../lib/time.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  menuItemByText,
  queryMenuItemByText,
} from "./sidebar-test-helpers.tsx";
import {
  chatEventsContract,
  chatThreadByIdContract,
  chatThreadsContract,
  chatThreadPinOrderContract,
  type ChatThreadSnapshotProjection,
} from "@okouai/api-contracts/contracts/chat-threads";

const context = testContext();

async function options(name: string, action: "Rename" | "Delete") {
  click(await screen.findByLabelText("Options for " + name));
  await screen.findByRole("menu");
  click(menuItemByText(action));
  return screen.findByRole("dialog", {
    name: action === "Delete" ? "Delete Project?" : "Rename Project",
  });
}
async function save(dialog: HTMLElement, name: string) {
  await fill(within(dialog).getByRole("textbox"), name);
  click(await findFastControl("button", "Save", dialog));
}
const folder = (name: string) => {
  return findFastControl("button", "Show or hide chats in " + name);
};
test("projects-025 Creating a Project opens its home and returning to the conversation preserves it through rename and deletion", async () => {
  const release = context.mocks.deferred<void>();
  const ws = await projectEditor(context, [], {
    path: "chat",
    createGate: release.promise,
  });
  click(await findFastControl("button", "Create Project"));
  const create = await screen.findByRole("dialog", { name: "Create Project" });
  await fill(within(create).getByRole("textbox"), "Campaign");
  click(await findFastControl("button", "Create project", create));
  const id = await ws.creating;
  await expect(folder("Campaign")).resolves.toHaveAttribute(
    "aria-expanded",
    "true",
  );
  expect(create).not.toBeInTheDocument();
  await waitFor(() => {
    expect(location.pathname).toBe("/projects/" + id);
  });
  release.resolve();
  click(await findFastControl("link", "Existing conversation"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + ws.ordinary);
  });
  const rename = await options("Campaign", "Rename");
  await save(rename, "Campaign two");
  await folder("Campaign two");
  const deletion = await options("Campaign two", "Delete");
  click(await findFastControl("button", "Delete project only", deletion));
  await waitFor(() => {
    expect(deletion).not.toBeInTheDocument();
    expect(
      queryFastControl("button", "Show or hide chats in Campaign two"),
    ).toBeNull();
  });
  expect(location.pathname).toBe("/chats/" + ws.ordinary);
});
test("projects-027 Optimistic project deletion closes immediately and reports a server rejection", async () => {
  const gate = context.mocks.deferred<void>();
  const launch = project("Launch");
  const ws = await projectEditor(context, [launch], {
    path: "chat",
    onDelete: async () => {
      await gate.promise;
      return "fail";
    },
  });
  await folder("Launch");
  const deletion = await options("Launch", "Delete");
  click(await findFastControl("button", "Delete project only", deletion));
  await waitFor(() => {
    expect(deletion).not.toBeInTheDocument();
    expect(
      queryFastControl("button", "Show or hide chats in Launch"),
    ).toBeNull();
  });
  expect(gate.settled()).toBeFalsy();
  expect(location.pathname).toBe("/chats/" + ws.ordinary);
  gate.resolve();
  await expect(
    screen.findByText("Please retry removing this project"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/chats/" + ws.ordinary);
});

test("Deleting the currently open Project navigates Home while its request completes", async () => {
  const gate = context.mocks.deferred<void>();
  const finished = context.mocks.deferred<void>();
  const launch = project("Launch");
  await projectEditor(context, [launch], {
    path: `/projects/${launch.id}`,
    onDelete: async () => {
      await gate.promise;
      finished.resolve();
      return "ok";
    },
  });
  await folder("Launch");
  const deletion = await options("Launch", "Delete");
  click(await findFastControl("button", "Delete project only", deletion));
  await waitFor(() => {
    expect(deletion).not.toBeInTheDocument();
    expect(location.pathname).toBe("/");
    expect(
      queryFastControl("button", "Show or hide chats in Launch"),
    ).toBeNull();
  });
  expect(gate.settled()).toBeFalsy();
  gate.resolve();
  await finished.promise;
});
test("projects-049 The optimistic renamed folder appears before its persisted name replaces it", async () => {
  const gate = context.mocks.deferred<void>();
  const launch = project("Launch");
  await projectEditor(context, [launch], {
    path: "chat",
    renameGate: gate.promise,
    confirmedName: "Launch confirmed",
  });
  click(await screen.findByLabelText("Options for Launch"));
  await screen.findByRole("menu");
  await userEvent.keyboard("{F2}");
  const rename = await screen.findByRole("dialog", { name: "Rename Project" });
  expect(within(rename).getByRole("textbox")).toHaveValue("Launch");
  await save(rename, "Launch renamed");
  await expect(folder("Launch renamed")).resolves.toBeVisible();
  expect(rename).not.toBeInTheDocument();
  expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  gate.resolve();
  await expect(folder("Launch confirmed")).resolves.toBeVisible();
  expect(
    queryFastControl("button", "Show or hide chats in Launch renamed"),
  ).toBeNull();
});

test("A second project rename replaces the rejected draft with the persisted label", async () => {
  const ws = await projectEditor(context, [project("Atlas")], {
    path: "chat",
    rejectedName: "Atlas draft",
    confirmedName: "Coastal atlas",
  });
  await save(await options("Atlas", "Rename"), "Atlas draft");
  await expect(
    screen.findByText("The project was edited elsewhere"),
  ).resolves.toBeVisible();
  await expect(folder("Atlas draft")).resolves.toBeVisible();
  const retry = await options("Atlas draft", "Rename");
  expect(within(retry).getByRole("textbox")).toHaveValue("Atlas draft");
  await save(retry, "Atlas revised");
  await expect(folder("Coastal atlas")).resolves.toBeVisible();
  expect(
    queryFastControl("button", "Show or hide chats in Atlas draft"),
  ).toBeNull();
  expect(location.pathname).toBe("/chats/" + ws.ordinary);
});

test("a confirmed rename leaves another Project's unconfirmed edit intact", async () => {
  await projectEditor(context, [project("Atlas"), project("Beacon")], {
    rejectedName: "Atlas draft",
    confirmedName: "Beacon confirmed",
  });
  await save(await options("Atlas", "Rename"), "Atlas draft");
  await screen.findByText("The project was edited elsewhere");
  const rename = await options("Beacon", "Rename");
  expect(within(rename).getByRole("textbox")).toHaveValue("Beacon");
  await save(rename, "Beacon revised");
  await folder("Beacon confirmed");
  expect(
    queryFastControl("button", "Show or hide chats in Atlas draft"),
  ).toBeInTheDocument();
});

test("Project deletion previews ten titles and deletes all eleven confirmed threads, including archived chats", async () => {
  const collection = project("Field notes");
  const records = Array.from({ length: 11 }, (_, index) => {
    return chatListThread(index + 1, "Field record " + (index + 1), {
      archived: index === 0,
      projectId: collection.id,
    });
  });
  await projectEditor(context, [collection], { threads: records });
  const deleted: string[] = [];
  context.mocks.api(chatThreadByIdContract.delete, ({ params, respond }) => {
    deleted.push(params.id);
    return respond(204);
  });
  context.mocks.api(chatThreadsContract.events, ({ query, respond }) => {
    const events = deleted.map((id, index) => {
      return chatListEvent(719, index + 2, "deleted", id);
    });
    return respond(200, {
      events: events.filter((event) => {
        return event.seqId > (query.sinceSeqId ?? 0);
      }),
      hasMore: false,
    });
  });
  const choices = await options(collection.name, "Delete");
  click(
    await findFastControl("button", "Delete project and 11 threads", choices),
  );
  const review = await screen.findByRole("dialog", {
    name: "Delete project and threads?",
  });
  expect(review).toHaveAccessibleDescription(/11 threads/);
  expect(within(review).getAllByRole("listitem")).toHaveLength(10);
  expect(within(review).getByText("Field record 11")).toBeInTheDocument();
  click(await findFastControl("button", "Permanently delete", review));
  await waitFor(() => {
    expect(review).not.toBeInTheDocument();
  });
  expect(deleted.sort()).toStrictEqual(
    records
      .map((thread) => {
        return thread.id;
      })
      .sort(),
  );
});

test("Permanent project deletion waits for the first input in a confirmed chat", async () => {
  const collection = project("Field notes");
  const sending = context.mocks.deferred<void>();
  const finish = context.mocks.deferred<void>();
  mockChatLifecycle(context, {
    onThreadCreate: ({ clientThreadId, eventId }) => {
      if (!clientThreadId || !eventId) {
        throw new Error("Missing chat creation identity");
      }
      stream.setEvents([
        chatListEvent(719, 2, "created", clientThreadId, {
          id: eventId,
          projectId: collection.id,
          title: "Orchid survey",
        }),
      ]);
    },
  });
  const stream = installChatListStream(context, { caseId: 719, snapshot: [] });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [collection],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    sending.resolve();
    await finish.promise;
    return respond(201, { threadId: body.threadId! });
  });
  await setupPage({ context, path: "/projects/" + collection.id });
  await sendText("Start a survey");
  try {
    await sending.promise;
    context.mocks.ably.trigger("threadListChanged");
    await screen.findByText("Orchid survey", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    const choices = await options(collection.name, "Delete");
    click(
      await findFastControl("button", "Delete project and 1 thread", choices),
    );
    const review = await screen.findByRole("dialog", {
      name: "Delete project and threads?",
    });
    expect(within(review).getByText("Orchid survey")).toBeInTheDocument();
    await expect(
      findFastControl("button", "Permanently delete", review),
    ).resolves.toBeDisabled();
  } finally {
    finish.resolve();
  }
  await waitFor(() => {
    expect(queryFastControl("button", "Permanently delete")).toBeEnabled();
  });
});

test("Deleting an empty project offers only project-only deletion", async () => {
  const empty = project("Empty notes");
  await projectEditor(context, [empty]);
  const choices = await options(empty.name, "Delete");
  await expect(
    findFastControl("button", "Delete project only", choices),
  ).resolves.toBeEnabled();
  expect(queryFastControl("button", /Delete project and/, choices)).toBeNull();
});

test("leaving a failed deletion keeps its thread list and error out of the next Project", async () => {
  const launch = project("Launch");
  const research = project("Research");
  context.mocks.api(chatThreadByIdContract.delete, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Thread no longer available" },
    });
  });
  await projectEditor(context, [launch, research], {
    threads: [
      chatListThread(1, "Launch checklist", { projectId: launch.id }),
      chatListThread(2, "Research notes", { projectId: research.id }),
    ],
  });
  async function reviewThreads(name: string) {
    const choices = await options(name, "Delete");
    click(
      await findFastControl("button", "Delete project and 1 thread", choices),
    );
    return screen.findByRole("dialog", { name: "Delete project and threads?" });
  }
  const review = await reviewThreads(launch.name);
  expect(within(review).getByText("Launch checklist")).toBeInTheDocument();
  click(await findFastControl("button", "Permanently delete", review));
  await within(review).findByText(/Deletion stopped/);
  click(await findFastControl("button", "Back", review));
  const choices = await screen.findByRole("dialog", {
    name: "Delete Project?",
  });
  click(await findFastControl("button", "Close", choices));
  await waitFor(() => {
    expect(choices).not.toBeInTheDocument();
  });
  const next = await reviewThreads(research.name);
  expect(within(next).getByText("Research notes")).toBeInTheDocument();
  expect(within(next).queryByText("Launch checklist")).toBeNull();
  expect(within(next).queryByRole("alert")).toBeNull();
});

test("Moving the last thread out before permanent deletion requires a fresh confirmation", async () => {
  const collection = project("Harbor logs");
  const entry = chatListThread(1, "Harbor entry", {
    archived: true,
    projectId: collection.id,
  });
  await projectEditor(context, [collection], { threads: [entry] });
  const choices = await options(collection.name, "Delete");
  click(
    await findFastControl("button", "Delete project and 1 thread", choices),
  );
  const review = await screen.findByRole("dialog", {
    name: "Delete project and threads?",
  });
  expect(within(review).getByText("Harbor entry")).toBeInTheDocument();
  context.mocks.api(chatThreadsContract.events, ({ respond }) => {
    return respond(200, {
      events: [
        chatListEvent(719, 2, "project_updated", entry.id, { projectId: null }),
      ],
      hasMore: false,
    });
  });
  click(await findFastControl("button", "Permanently delete", review));
  await within(review).findByText(/Review the updated list and confirm again/);
  expect(review).toHaveAccessibleDescription(/0 threads/);
});

function chatListProject(name: string, sortOrder: string): Project {
  return {
    id: crypto.randomUUID(),
    name,
    sortOrder,
    createdAt: "2026-08-01T00:00:00Z",
    updatedAt: "2026-08-01T00:00:00Z",
  };
}
async function open(
  projects: Project[],
  threads: ChatThreadSnapshotProjection[],
  page: Partial<Pick<Parameters<typeof setupPage>[0], "path">> = {},
) {
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects,
      latestSeqId: 1,
      latestEventId: crypto.randomUUID(),
    });
  });
  installChatListStream(context, { caseId: 848, snapshot: threads });
  installActiveChatBoundaries(context);
  context.mocks.api(
    chatThreadPinOrderContract.reorder,
    ({ params, body, respond }) => {
      const thread = threads.find((t) => {
        return t.id === params.id;
      });
      if (!thread) {
        throw new Error("Unknown chat");
      }
      thread.pinOrder = body.pinOrder;
      return respond(204);
    },
  );
  await setupPage({
    context,
    path: "/",
    auth: chatListAuth(848),
    ...page,
    cachedChatThreadEvents: cachedChatListEvents(848, threads),
  });
}
function handle(name: string) {
  return findFastControl("button", "Show or hide chats in " + name);
}
function children(p: Project) {
  const container = document.querySelector<HTMLElement>(
    '[data-project-children-id="' + p.id + '"]',
  );
  if (!container) {
    throw new Error("Project children not rendered: " + p.name);
  }
  return container;
}
function titles(p: Project) {
  return queryAllByRoleFast("link", children(p)).map((link) => {
    return link.querySelector('[data-slot="sidebar-thread-title"]')
      ?.textContent;
  });
}
test("project-chat-list-001 expanding active and empty projects keeps inbox-empty and archive controls out of view", async () => {
  const launch = chatListProject("Launch", "a0"),
    research = chatListProject("Research", "a1"),
    active = chatListThread(11, "Coastal launch", { projectId: launch.id }),
    archived = chatListThread(12, "Retired notebook", { archived: true });
  await open([launch, research], [active, archived]);
  const list = await handle("Launch");
  expect(list).toHaveAttribute("aria-expanded", "false");
  const inbox = () => {
    expect(screen.queryByText("No unarchived chats")).toBeNull();
    expect(screen.queryByText("Show all chats")).toBeNull();
  };
  inbox();
  click(list);
  await waitFor(() => {
    expect(titles(launch)).toContain("Coastal launch");
  });
  inbox();
  const researchHandle = await handle("Research");
  click(researchHandle);
  await waitFor(() => {
    expect(researchHandle).toHaveAttribute("aria-expanded", "true");
  });
  expect(
    document.querySelector('[data-project-children-id="' + research.id + '"]'),
  ).toBeNull();
  inbox();
});
test("project-chat-list-007 expanding a project with only archived chats renders no placeholder rows and the global filter reveals its chat while preserving the current conversation", async () => {
  const launch = chatListProject("Launch", "a0"),
    research = chatListProject("Research", "a1"),
    active = chatListThread(14, "Outside notes"),
    old = chatListThread(15, "Archived launch", {
      archived: true,
      projectId: launch.id,
    });
  await open([launch, research], [active, old], {
    path: "/chats/" + active.id,
  });
  const researchHandle = await handle("Research");
  click(researchHandle);
  await waitFor(() => {
    expect(researchHandle).toHaveAttribute("aria-expanded", "true");
  });
  const launchHandle = await handle("Launch");
  click(launchHandle);
  await waitFor(() => {
    expect(launchHandle).toHaveAttribute("aria-expanded", "true");
  });
  expect(
    document.querySelector('[data-project-children-id="' + research.id + '"]'),
  ).toBeNull();
  expect(
    document.querySelector('[data-project-children-id="' + launch.id + '"]'),
  ).toBeNull();
  expect(screen.queryByText("Show all chats")).toBeNull();
  click(await findFastControl("button", "Open chat list menu"));
  click(within(await screen.findByRole("menu")).getByText("All"));
  await waitFor(() => {
    expect(titles(launch)).toContain("Archived launch");
  });
  expect(location.pathname).toBe("/chats/" + active.id);
});
test("project-chat-list-009 moving a project pin up and down never brings in an outside pin", async () => {
  const launch = chatListProject("Launch", "a0"),
    pinnedAt = "2026-08-02T09:00:00Z",
    first = chatListThread(17, "First pin", {
      projectId: launch.id,
      pinnedAt,
      pinOrder: "a0",
    }),
    second = chatListThread(18, "Second pin", {
      projectId: launch.id,
      pinnedAt,
      pinOrder: "a2",
    }),
    regular = chatListThread(19, "Regular chat", { projectId: launch.id }),
    outside = chatListThread(20, "Outside pin", { pinnedAt, pinOrder: "a1" });
  await open([launch], [first, second, regular, outside]);
  click(await handle("Launch"));
  const initial = ["First pin", "Second pin", "Regular chat"];
  await waitFor(() => {
    expect(titles(launch)).toStrictEqual(initial);
  });
  async function move(direction: "up" | "down") {
    const link = await findFastControl("link", /Second pin/, children(launch));
    const row = link.closest("[data-project-row-id]");
    if (!(row instanceof HTMLElement)) {
      throw new Error("Missing project chat row");
    }
    click(await within(row).findByTestId("chat-thread-menu-trigger"));
    const menu = await screen.findByRole("menu");
    click(await within(menu).findByText("Move " + direction));
  }
  await move("up");
  await waitFor(() => {
    expect(titles(launch)).toStrictEqual([
      "Second pin",
      "First pin",
      "Regular chat",
    ]);
  });
  await move("down");
  await waitFor(() => {
    expect(titles(launch)).toStrictEqual(initial);
  });
});
test("project-chat-list-011 folding Launch twice preserves the selected outside conversation and its address", async () => {
  const launch = chatListProject("Launch", "a0"),
    inside = chatListThread(21, "Launch planning", { projectId: launch.id }),
    outside = chatListThread(22, "Current notes");
  await open([launch], [inside, outside], { path: "/chats/" + outside.id });
  const current = await findFastControl("link", /Current notes/);
  expect(current).toHaveAttribute("aria-current", "page");
  const trigger = await handle("Launch");
  expect(trigger).toHaveAttribute("aria-expanded", "false");
  click(trigger);
  await waitFor(() => {
    expect(titles(launch)).toContain("Launch planning");
  });
  click(trigger);
  await waitFor(() => {
    expect(trigger).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByText("Launch planning")).toBeNull();
  });
  expect(current).toHaveAttribute("aria-current", "page");
  expect(location.pathname).toBe("/chats/" + outside.id);
});

test("Project archive action shows the keyboard shortcut", async () => {
  const client = chatListProject("Seaside research", "a0");
  await open([client], []);
  click(await findFastControl("button", "Options for Seaside research"));
  await screen.findByRole("menu");
  const rename = menuItemByText("Rename");
  expect(rename).toHaveTextContent("F2");
  expect(rename).toHaveAttribute("aria-keyshortcuts", "F2");
  const archiveHint = expect.stringContaining("Ctrl+Shift+X");
  expect(queryMenuItemByText("Archive")?.textContent).toStrictEqual(
    archiveHint,
  );
});

function projectRows(projectId: string) {
  return [
    ...document.querySelectorAll<HTMLElement>(
      `[data-project-row-id="${projectId}"]`,
    ),
  ];
}

function threadLink(threadId: string) {
  return document.querySelector<HTMLAnchorElement>(
    `[data-sidebar-chat-thread-id="${threadId}"]`,
  );
}

test("All shows active and archived chats both inside and outside Projects", async () => {
  const current = chatListProject("Current work", "a0");
  const previous = { ...chatListProject("Past work", "a1"), archived: true };
  const notes = chatListThread(11, "Notes");
  const oldNotes = chatListThread(12, "Old notes", {
    archived: true,
    muted: true,
  });
  const planning = chatListThread(13, "Planning", { projectId: current.id });
  const history = chatListThread(14, "History", {
    projectId: current.id,
    archived: true,
  });
  const handoff = chatListThread(15, "Handoff", { projectId: previous.id });
  await open(
    [current, previous],
    [notes, oldNotes, planning, history, handoff],
    { path: "/chats/" + planning.id },
  );

  await waitFor(() => {
    expect(threadLink(planning.id)).toBeVisible();
    expect(threadLink(notes.id)).toBeVisible();
  });
  expect(threadLink(oldNotes.id)).toBeNull();
  expect(threadLink(history.id)).toBeNull();
  expect(projectRows(previous.id)).toHaveLength(0);

  click(await findFastControl("button", "Open chat list menu"));
  const menu = await screen.findByRole("menu");
  expect(within(menu).getByText("Unarchived")).toBeVisible();
  click(within(menu).getByText("All"));
  click(await handle(previous.name));
  await waitFor(() => {
    for (const thread of [notes, oldNotes, planning, history, handoff]) {
      expect(threadLink(thread.id)).toBeVisible();
    }
  });
  expect(location.pathname).toBe("/chats/" + planning.id);

  click(await findFastControl("button", "Open chat list menu"));
  click(within(await screen.findByRole("menu")).getByText("Unarchived"));
  await waitFor(() => {
    expect(threadLink(notes.id)).toBeVisible();
    expect(threadLink(oldNotes.id)).toBeNull();
    expect(projectRows(previous.id)).toHaveLength(0);
  });
});

test("Show all chats in the empty mobile list reveals an archived Project's unarchived chat", async () => {
  context.mocks.browser.matchMedia((query) => {
    return (
      query === "(pointer: coarse)" || query === "(display-mode: standalone)"
    );
  });
  const previous = { ...chatListProject("Past work", "a0"), archived: true };
  const handoff = chatListThread(15, "Handoff", { projectId: previous.id });
  await open([previous], [handoff]);
  await screen.findByText("No unarchived chats");
  click(await findFastControl("button", "Show all chats"));
  click(await handle(previous.name));
  await waitFor(() => {
    expect(threadLink(handoff.id)).toBeVisible();
  });
  expect(location.pathname).toBe("/");
});

async function openProjectForArchiveShortcut(current: Project, other: Project) {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const workspace = installContinuityWorkspace(context, {
    caseId: 332,
    threads: [],
  });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [current, other],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  context.mocks.api(projectsContract.events, ({ respond }) => {
    return respond(200, { events: [], hasMore: false });
  });
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, { draftUserMessage: null, draftAttachments: null });
  });
  await setupPage({
    context,
    path: `/projects/${current.id}`,
    ...workspace.pageOptions,
  });
  await expect(handle(current.name)).resolves.toBeInTheDocument();
}

function pressMacArchiveShortcut() {
  return fireEvent.keyDown(document, {
    key: "X",
    code: "KeyX",
    metaKey: true,
    shiftKey: true,
  });
}

test("The Project page offers F2 rename", async () => {
  await openProjectForArchiveShortcut(
    chatListProject("Launch", "a0"),
    chatListProject("Research", "a1"),
  );
  await userEvent.keyboard("{F2}");
  const dialog = await screen.findByRole("dialog", { name: "Rename Project" });
  expect(within(dialog).getByRole("textbox")).toHaveValue("Launch");
});

test("The Mac archive shortcut toggles the current Project and follows focus to another Project row", async () => {
  const launch = chatListProject("Launch", "a0");
  const research = chatListProject("Research", "a1");
  context.mocks.api(projectsContract.update, ({ params, body, respond }) => {
    const project = [launch, research].find((item) => {
      return item.id === params.id;
    });
    if (!project) {
      throw new Error("Unknown Project");
    }
    return respond(200, { ...project, archived: body.archived });
  });
  await openProjectForArchiveShortcut(launch, research);

  pressMacArchiveShortcut();
  await waitFor(() => {
    expect(projectRows(launch.id)).toHaveLength(0);
  });
  await expect(handle(research.name)).resolves.toBeInTheDocument();

  pressMacArchiveShortcut();
  await expect(handle(launch.name)).resolves.toBeInTheDocument();

  (await handle(research.name)).focus();
  await userEvent.keyboard("{Meta>}{Shift>}x{/Shift}{/Meta}");
  await waitFor(() => {
    expect(projectRows(research.id)).toHaveLength(0);
  });
  await expect(handle(launch.name)).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(`/projects/${launch.id}`);
});

test.each([
  { mobile: false, rejected: false },
  { mobile: true, rejected: false },
  { mobile: false, rejected: true },
])(
  "Project archive and restore update before confirmation and reconcile later events (mobile: $mobile, rejected: $rejected)",
  async ({ mobile, rejected }) => {
    const launchId = "30000000-0000-4000-8000-000000000081";
    const at = "2026-11-02T00:00:00.000Z";
    let currentTime = Date.parse("2026-11-03T00:00:00.000Z");
    mockNow(() => {
      return currentTime;
    }, context.signal);
    context.mocks.browser.matchMedia((query) => {
      return query === "(min-width: 48rem)" && !mobile;
    });
    const toggle = (name: string) => {
      return queryFastControl("button", "Show or hide chats in " + name);
    };
    const archiveResponse = context.mocks.deferred<void>();
    const restoreResponse = context.mocks.deferred<void>();
    const ordinary = continuityThread(328, 1, "Ordinary chat");
    const planning = {
      ...continuityThread(328, 2, "Launch planning"),
      projectId: launchId,
    };
    const workspace = installContinuityWorkspace(context, {
      caseId: 328,
      threads: [ordinary, planning],
    });
    const project = {
      id: launchId,
      name: "Launch",
      createdAt: at,
      updatedAt: at,
    };
    context.mocks.api(projectsContract.snapshot, ({ respond }) => {
      return respond(200, {
        projects: [project],
        latestEventId: null,
        latestSeqId: 1,
      });
    });
    context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
      return respond(200, {
        threads: { [planning.id]: "unread" },
        unreadAt: { [planning.id]: at },
      });
    });
    const events: ProjectEvent[] = [];
    context.mocks.api(projectsContract.events, ({ query, respond }) => {
      return respond(200, {
        events: events.filter((event) => {
          return event.seqId > query.sinceSeqId;
        }),
        hasMore: false,
      });
    });
    context.mocks.api(projectsContract.update, async ({ body, respond }) => {
      const { archived } = body;
      if (archived === undefined) {
        throw new Error("Expected a Project archive or restore");
      }
      await (archived ? archiveResponse.promise : restoreResponse.promise);
      if (archived && rejected) {
        return respond(409, {
          error: {
            code: "CONFLICT",
            message: "Archive confirmation unavailable",
          },
        });
      }
      const name = archived ? "Launch saved" : "Launch restored";
      events.push({
        id: body.eventId,
        seqId: events.length + 2,
        projectId: launchId,
        kind: "renamed",
        name,
        archived,
        lastArchivedAt: at,
        createdAt: at,
      });
      currentTime += 1000;
      context.mocks.ably.trigger("threadListChanged");
      return respond(200, { ...project, name, archived, lastArchivedAt: at });
    });
    await setupPage({
      context,
      path: mobile ? "/" : `/chats/${ordinary.id}`,
      ...workspace.pageOptions,
    });
    await waitFor(() => {
      expect(toggle("Launch")).toHaveAccessibleDescription("Unread");
    });
    click(await handle("Launch"));
    await waitFor(() => {
      expect(threadLink(planning.id)).toHaveAccessibleName(
        "Launch planning Unread",
      );
    });
    click(await findFastControl("button", "Options for Launch"));
    await screen.findByRole("menu");
    if (mobile) {
      click(menuItemByText("Archive"));
    } else {
      await userEvent.keyboard("{Control>}{Shift>}x{/Shift}{/Control}");
    }
    await waitFor(() => {
      expect(projectRows(launchId)).toHaveLength(0);
    });
    expect(archiveResponse.settled()).toBeFalsy();

    click(await findFastControl("button", "Open chat list menu"));
    await screen.findByRole("menu");
    click(menuItemByText("All"));
    await waitFor(() => {
      expect(toggle("Launch")).toBeInTheDocument();
    });
    expect(titles(project)).toStrictEqual(["Launch planning"]);
    archiveResponse.resolve();
    if (rejected) {
      await screen.findByText("Archive confirmation unavailable");
    } else {
      await handle("Launch saved");
    }
    const archivedName = rejected ? "Launch" : "Launch saved";
    click(await findFastControl("button", `Options for ${archivedName}`));
    await screen.findByRole("menu");
    click(menuItemByText("Unarchive"));
    await waitFor(() => {
      expect(projectRows(launchId)).toHaveLength(2);
    });
    expect(restoreResponse.settled()).toBeFalsy();

    click(await findFastControl("button", "Open chat list menu"));
    await screen.findByRole("menu");
    click(menuItemByText("Unarchived"));
    await waitFor(() => {
      expect(toggle(archivedName)).toBeInTheDocument();
    });
    expect(titles(project)).toStrictEqual(["Launch planning"]);
    // Restoring retains the archive cutoff instead of reviving old unread state.
    expect(threadLink(planning.id)).toHaveAccessibleName("Launch planning");
    restoreResponse.resolve();
    await waitFor(() => {
      expect(toggle("Launch restored")).toBeInTheDocument();
    });

    // The restore receipt also settles a rejected archive. Once settled,
    // neither local edit can hide a later archive from another client.
    events.push({
      id: crypto.randomUUID(),
      seqId: events.length + 2,
      projectId: launchId,
      kind: "renamed",
      name: "Launch remote",
      archived: true,
      lastArchivedAt: at,
      createdAt: at,
    });
    currentTime += 1000;
    context.mocks.ably.trigger("threadListChanged");
    await waitFor(() => {
      expect(projectRows(launchId)).toHaveLength(0);
    });
    click(await findFastControl("button", "Open chat list menu"));
    await screen.findByRole("menu");
    click(menuItemByText("All"));
    await waitFor(() => {
      expect(toggle("Launch remote")).toBeInTheDocument();
    });
    expect(titles(project)).toStrictEqual(["Launch planning"]);
  },
);
