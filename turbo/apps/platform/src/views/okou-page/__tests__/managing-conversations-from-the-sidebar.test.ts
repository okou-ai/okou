import {
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatEventsContract,
  chatThreadArchiveContract,
  chatThreadByIdContract,
  chatThreadModelSelectionContract,
  chatThreadMuteContract,
  chatThreadsContract,
  type ChatThreadEvent,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  click,
  fill,
  setupPage,
  startPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  chatListEvent,
  chatListThread,
  installChatListStream,
  sidebarThreadTitles,
} from "./chat-list-test-helpers.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import { findEnabledButton, sendText } from "./chat-run-test-fixtures.ts";

import {
  mockSidebarThreadStory,
  menuItemByText,
  openThreadMenu,
} from "./sidebar-test-helpers.tsx";
const context = testContext(),
  release = chatListThread(11, "Release plan"),
  incident = chatListThread(10, "Incident notes"),
  quiet = chatListThread(9, "Quiet task"),
  archived = chatListThread(8, "Archived context", { archived: true });
const route = (id: string) => {
  return "/chats/" + id;
};
async function workspace(
  threads: ReturnType<typeof chatListThread>[],
  path: string,
  configure?: () => void,
  keepPanel = false,
) {
  context.mocks.browser.matchMedia((q) => {
    return q.includes("min-width");
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 864,
    threads,
  });
  mockSidebarThreadStory(context, threads);
  configure?.();
  await setupPage({
    context,
    ...pageOptions,
    path,
    featureSwitches: keepPanel
      ? { [FeatureSwitchKey.KeepPanelOnNavigation]: true }
      : undefined,
  });
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toContain(threads[0]!.title);
  });
}
function unreadThread(id: string) {
  return () => {
    context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
      return respond(200, {
        threads: { [id]: "unread" },
        unreadAt: { [id]: "2026-10-01T12:00:00Z" },
      });
    });
  };
}
function menuChoice(label: string) {
  return waitFor(() => {
    const opt = [
      ...queryAllByRoleFast("menuitem"),
      ...queryAllByRoleFast("menuitemradio"),
    ].find((e) => {
      return e.textContent?.trim().startsWith(label);
    });
    expect(opt).toBeDefined();
    return opt!;
  });
}
async function action(title: string, label: string) {
  openThreadMenu(title);
  click(await menuChoice(label));
}
async function deletion(title: string) {
  await action(title, "Delete");
  return screen.findByRole("dialog", { name: "Delete chat?" });
}
async function confirm(box: HTMLElement) {
  click(await findFastControl("button", "Delete", box));
  await screen.findByText("Chat deleted");
}
async function filter(name: string) {
  click(await findFastControl("button", "Open chat list menu"));
  click(await menuChoice(name));
}
async function titles(...names: string[]) {
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual(names);
  });
}
test("sidebar-chat-history-002 Cancelling deletion preserves Release plan and confirming removes only that chat", async () => {
  await workspace([release, incident], route(release.id));
  const first = await deletion("Release plan");
  for (const clause of [
    "permanently delete",
    "stopped immediately",
    "linked automations will be paused",
    "cannot be undone",
  ]) {
    expect(first).toHaveTextContent(clause);
  }
  click(await findFastControl("button", "Cancel", first));
  await titles("Release plan", "Incident notes");
  expect(location.pathname).toBe(route(release.id));
  await confirm(await deletion("Release plan"));
  await titles("Incident notes");
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  await expect(findComposer()).resolves.toBeVisible();
});
test.each([
  ["sidebar-chat-history-003", "Release plan"],
  ["sidebar-chat-history-005", "Incident notes"],
] as const)(
  "%s Deleting %s leaves the correct composer and conversation open",
  async (id, title) => {
    const last = id.endsWith("003");
    await workspace(last ? [release] : [release, incident], route(release.id));
    await confirm(await deletion(title));
    await titles(...(last ? [] : ["Release plan"]));
    await waitFor(() => {
      return expect(location.pathname).toBe(last ? "/" : route(release.id));
    });
    await expect(findComposer()).resolves.toBeVisible();
  },
);
test("A send waiting for Auto skips the deleted chat and another chat can still send", async () => {
  const switching = context.mocks.deferred<string | null>();
  const finish = context.mocks.deferred<void>();
  const sent: string[] = [];
  const original = { ...release, selectedModel: "retired-model" };
  await workspace([original, incident], route(original.id), () => {
    context.mocks.api(
      chatThreadModelSelectionContract.update,
      async ({ body, respond }) => {
        switching.resolve(body.model);
        await finish.promise;
        return respond(204);
      },
    );
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      sent.push(body.threadId!);
      return respond(201, { threadId: body.threadId! });
    });
  });
  await fill(await findComposer(), "Check the release");
  click(await findEnabledButton("Send"));
  try {
    await expect(switching.promise).resolves.toBeNull();
    await confirm(await deletion("Release plan"));
    await titles("Incident notes");
    await waitFor(() => {
      expect(location.pathname).toBe("/");
    });
  } finally {
    finish.resolve();
  }
  click(await findFastControl("link", "Incident notes"));
  await waitFor(() => {
    expect(location.pathname).toBe(route(incident.id));
  });
  await sendText("Check the incident");
  await waitFor(() => {
    expect(sent).toStrictEqual([incident.id]);
  });
});

test("Switching chats during deletion keeps the new destination and removes the confirmed chat", async () => {
  const received = context.mocks.deferred<void>();
  const complete = context.mocks.deferred<void>();
  await workspace([release, incident], route(release.id), () => {
    context.mocks.api(chatThreadByIdContract.delete, async ({ respond }) => {
      received.resolve();
      await complete.promise;
      return respond(204);
    });
  });
  const dialog = await deletion("Release plan");
  click(await findFastControl("button", "Delete", dialog));
  await received.promise;
  try {
    await titles("Release plan", "Incident notes");
    openThreadMenu("Release plan");
    expect(menuItemByText("Delete")).toHaveAttribute("aria-disabled", "true");
    await userEvent.setup({ delay: null }).keyboard("{Escape}");
    click(await findFastControl("link", "Incident notes"));
    await waitFor(() => {
      expect(location.pathname).toBe(route(incident.id));
    });
  } finally {
    complete.resolve();
  }
  await titles("Incident notes");
  expect(location.pathname).toBe(route(incident.id));
});

test.each([
  { pane: "main", path: route(release.id), destination: "/", status: 204 },
  {
    pane: "side",
    path: route(incident.id) + "?pnl_type=chat&pnl_threadId=" + release.id,
    destination: route(incident.id),
    status: 404,
  },
])(
  "Returning from Workflows skips a $pane chat deleted while away ($status)",
  async ({ path, destination, status }) => {
    const received = context.mocks.deferred<void>();
    const complete = context.mocks.deferred<void>();
    const threads = [release, incident];
    function configure() {
      const stream = installChatListStream(context, {
        caseId: 864,
        snapshot: threads,
      });
      context.mocks.api(chatThreadByIdContract.delete, async ({ respond }) => {
        received.resolve();
        await complete.promise;
        if (status === 204) {
          return respond(204);
        }
        stream.setEvents([chatListEvent(864, 2, "deleted", release.id)]);
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Chat thread not found" },
        });
      });
    }
    await workspace(threads, path, configure, true);
    await screen.findByText("Release plan", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    const dialog = await deletion("Release plan");
    click(await findFastControl("button", "Delete", dialog));
    await received.promise;
    function rail() {
      return screen.getByTestId("labeled-nav-rail");
    }
    function returnLink() {
      return queryFastControl("link", "Okou", rail());
    }
    try {
      click(await findFastControl("link", "Workflows", rail()));
      await screen.findByRole("heading", { name: "Workflows" });
      expect(returnLink()).toHaveAttribute("href", path);
    } finally {
      complete.resolve();
    }
    await waitFor(() => {
      expect(returnLink()).toHaveAttribute("href", destination);
    });
    expect(location.pathname).toBe("/workflows");
    click(await findFastControl("link", "Okou", rail()));
    await waitFor(() => {
      expect(location.pathname + location.search).toBe(destination);
    });
  },
);

async function workspaceWithMissingChat(
  path: string,
  events: readonly ChatThreadEvent[] = [],
) {
  const threads = [release, incident];
  await workspace(threads, path, () => {
    const stream = installChatListStream(context, {
      caseId: 864,
      snapshot: threads,
    });
    context.mocks.api(chatThreadByIdContract.delete, ({ respond }) => {
      stream.setEvents(events);
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    });
  });
}

test.each([204, 404])(
  "Deleting the chat in the side panel closes only that panel after a %d response",
  async (status) => {
    const path =
      route(incident.id) + "?pnl_type=chat&pnl_threadId=" + release.id;
    if (status === 204) {
      await workspace([release, incident], path);
    } else {
      await workspaceWithMissingChat(path, [
        chatListEvent(864, 2, "deleted", release.id),
      ]);
    }
    await screen.findByText("Release plan", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    const dialog = await deletion("Release plan");
    click(await findFastControl("button", "Delete", dialog));
    await titles("Incident notes");
    await waitFor(() => {
      expect(location.search).toBe("");
    });
    expect(location.pathname).toBe(route(incident.id));
    expect(screen.queryByText("Chat thread not found")).toBeNull();
    await expect(findComposer()).resolves.toBeVisible();
  },
);

test.each([
  ["deleted", release, "/"],
  ["hidden", incident, route(incident.id)],
] as const)(
  "Confirming after the chat was %s elsewhere reconciles the sidebar and keeps other chats open",
  async (change, active, destination) => {
    await workspaceWithMissingChat(route(active.id), [
      change === "deleted"
        ? chatListEvent(864, 2, "deleted", release.id)
        : chatListEvent(864, 2, "sort_touched", release.id, { hidden: true }),
      chatListEvent(864, 3, "renamed", incident.id, {
        title: "Latest notes",
      }),
    ]);
    const dialog = await deletion("Release plan");
    click(await findFastControl("button", "Delete", dialog));
    await titles("Latest notes");
    await waitFor(() => {
      expect(location.pathname).toBe(destination);
    });
    expect(screen.queryByText("Chat thread not found")).toBeNull();
  },
);

test("A late startup refresh keeps the deletion confirmed by a newer list sync", async () => {
  const started = context.mocks.deferred<void>();
  const finish = context.mocks.deferred<void>();
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 864,
    threads: [release, incident, archived],
  });
  let deleted = false;
  context.mocks.api(chatThreadsContract.events, async ({ respond }) => {
    if (!deleted) {
      started.resolve();
      await finish.promise;
      return respond(200, { events: [], hasMore: false });
    }
    return respond(200, {
      events: [chatListEvent(864, 2, "deleted", release.id)],
      hasMore: false,
    });
  });
  context.mocks.api(chatThreadByIdContract.delete, ({ respond }) => {
    deleted = true;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Chat thread not found" },
    });
  });
  const page = await startPage({
    context,
    ...pageOptions,
    path: route(incident.id),
  });
  try {
    await page.content;
    await started.promise;
    await titles("Release plan", "Incident notes");
    const dialog = await deletion("Release plan");
    click(await findFastControl("button", "Delete", dialog));
    await titles("Incident notes");
  } finally {
    finish.resolve();
  }
  await page.ready;
  await filter("All");
  await screen.findByText("Archived context");
  expect(sidebarThreadTitles()).toStrictEqual([
    "Incident notes",
    "Archived context",
  ]);
});

test("A rejected deletion keeps the still-visible chat accessible", async () => {
  await workspaceWithMissingChat(route(release.id));
  const dialog = await deletion("Release plan");
  click(await findFastControl("button", "Delete", dialog));
  await screen.findByText("Chat thread not found");
  await titles("Release plan", "Incident notes");
  expect(location.pathname).toBe(route(release.id));
  openThreadMenu("Release plan");
  expect(menuItemByText("Delete")).not.toHaveAttribute("aria-disabled", "true");
});

test("A failed list refresh after a missing chat response reports failure and allows retry", async () => {
  let attempts = 0;
  await workspace([release, incident], route(release.id), () => {
    context.mocks.api(chatThreadByIdContract.delete, ({ respond }) => {
      attempts++;
      if (attempts > 1) {
        return respond(204);
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    });
    context.mocks.api(chatThreadsContract.events, ({ respond }) => {
      if (attempts === 1) {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Access denied" },
        });
      }
      return respond(200, { events: [], hasMore: false });
    });
  });
  const dialog = await deletion("Release plan");
  click(await findFastControl("button", "Delete", dialog));
  await screen.findByText("Request failed");
  await titles("Release plan", "Incident notes");
  expect(location.pathname).toBe(route(release.id));
  await confirm(await deletion("Release plan"));
  await titles("Incident notes");
});

test.each([
  { label: "Mute", undo: chatThreadMuteContract.unmute },
  { label: "Archive", undo: chatThreadArchiveContract.unarchive },
])("Undo for $label cannot change a deleted chat", async ({ label, undo }) => {
  const writes: string[] = [];
  await workspace([release, quiet], route(release.id), () => {
    context.mocks.api(undo, ({ params, respond }) => {
      writes.push(params.id);
      return respond(204);
    });
  });
  await filter("All");
  await action("Quiet task", label);
  const undoButton = await findFastControl("button", "Undo");
  await confirm(await deletion("Quiet task"));
  await titles("Release plan");
  click(undoButton);
  await filter("Unarchived");
  await titles("Release plan");
  expect(writes).toStrictEqual([]);
  expect(location.pathname).toBe(route(release.id));
});

test("sidebar-chat-history-012 Undoing a mute restores the unread marker after explaining notification behavior", async () => {
  await workspace([release, quiet], route(release.id), unreadThread(quiet.id));
  await findFastControl("link", /Quiet task Unread/);
  await action("Quiet task", "Mute");
  await screen.findByText(
    /new replies won't show as unread or send push notifications/i,
  );
  await findFastControl("link", /Quiet task Muted/);
  click(await findFastControl("button", "Undo"));
  await expect(
    findFastControl("link", /Quiet task Unread/),
  ).resolves.toBeVisible();
});
test("sidebar-chat-history-018 Unmuting the only filtered chat empties Muted and Show all chats restores the inbox", async () => {
  await workspace([release, { ...quiet, muted: true }], route(release.id));
  await filter("Muted");
  await titles("Quiet task");
  await action("Quiet task", "Unmute");
  await expect(screen.findByText("No muted chats")).resolves.toBeVisible();
  await titles();
  click(await findFastControl("button", "Show all chats"));
  await titles("Release plan", "Quiet task");
});
test("sidebar-chat-history-022 Undo restores an archived muted chat after its distinct toast explains that new replies will not return it", async () => {
  await workspace([release, { ...quiet, muted: true }], route(release.id));
  await action("Quiet task", "Archive");
  await expect(
    screen.findByText(/muted, so new replies won't bring it back/i),
  ).resolves.toBeVisible();
  await titles("Release plan");
  click(await findFastControl("button", "Undo"));
  await titles("Release plan", "Quiet task");
});
test("sidebar-chat-history-021 The advertised archive shortcut toggles the current conversation out of and back into Unarchived", async () => {
  await workspace([release], route(release.id));
  openThreadMenu("Release plan");
  const archive = await menuChoice("Archive");
  expect(archive).toHaveTextContent(/Ctrl.*Shift.*X/i);
  expect(
    archive.getAttribute("aria-keyshortcuts")?.toLowerCase().split(" "),
  ).toStrictEqual(expect.arrayContaining(["control+shift+x", "meta+shift+x"]));
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  const archiveKey = () => {
    return fireEvent.keyDown(document, {
      key: "X",
      code: "KeyX",
      ctrlKey: true,
      shiftKey: true,
    });
  };
  archiveKey();
  await screen.findByText("No unarchived chats");
  await screen.findByText("Chat archived.");
  await titles();
  archiveKey();
  await screen.findByText("Chat unarchived");
  await titles("Release plan");
  expect(screen.queryByText("No unarchived chats")).toBeNull();
});
test("sidebar-chat-history-008 Unread and All filters navigate among genuinely archived and unread conversations", async () => {
  const shipped = chatListThread(6, "✅ Shipped notes"),
    review = chatListThread(7, "Waiting for review", { archived: true });
  await workspace(
    [release, shipped, archived, review],
    route(release.id),
    unreadThread(review.id),
  );
  await filter("Unread");
  await titles("Waiting for review");
  await waitFor(() => {
    return expect(location.pathname).toBe(route(review.id));
  });
  await filter("All");
  await titles(
    "Release plan",
    "Archived context",
    "Waiting for review",
    "✅ Shipped notes",
  );
  expect(location.pathname).toBe(route(review.id));
  await filter("Unarchived");
  await titles("Release plan", "✅ Shipped notes");
  await waitFor(() => {
    return expect(location.pathname).toBe(route(release.id));
  });
});
test("sidebar-chat-history-027 The new-chat shortcut and Chat navigation both return to the root composer", async () => {
  await workspace([release], route(release.id));
  const nav = await findFastControl("link", "Okou");
  expect(nav).toHaveAttribute("href", "/");
  fireEvent.keyDown(document, {
    key: "O",
    code: "KeyO",
    ctrlKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  await expect(findComposer()).resolves.toBeVisible();
  click(await findFastControl("link", "Release plan"));
  await waitFor(() => {
    return expect(location.pathname).toBe(route(release.id));
  });
  click(nav);
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  await expect(findComposer()).resolves.toBeVisible();
});
test("sidebar-chat-history-025 Starting a new My Okou chat from a retained research conversation uses the root chat destination", async () => {
  const research = chatListThread(21, "Research conversation");
  await workspace([research], route(research.id));
  click(await screen.findByText("New chat", { exact: true }));
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  const nav = await findFastControl("link", "Okou");
  expect(nav).toHaveAttribute("href", "/");
  click(nav);
  await waitFor(async () => {
    return await expect(findComposer()).resolves.toBeVisible();
  });
  expect(location.pathname).toBe("/");
});
test("sidebar-chat-history-028 The Chat rail action leaves the All list and restores Release plan at the root", async () => {
  await workspace([release, archived], route(release.id));
  await filter("All");
  await titles("Release plan", "Archived context");
  await screen.findByText("All", { exact: true });
  click(await findFastControl("link", "Okou"));
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  await titles("Release plan");
  expect(screen.queryByText("All", { exact: true })).toBeNull();
});

test("An archived chat hidden in the active sidebar can be opened from matching search titles", async () => {
  await workspace([release, archived], route(release.id));
  expect(sidebarThreadTitles()).not.toContain(archived.title);
  click(await screen.findByLabelText("Search workspace"));
  const dialog = await screen.findByRole("dialog");
  fireEvent.change(within(dialog).getByRole("combobox"), {
    target: { value: "archived context" },
  });
  const group = await within(dialog).findByRole("group", { name: "Threads" });
  click(within(group).getByText("Archived context"));
  await waitFor(() => {
    expect(location.pathname).toBe(route(archived.id));
  });
  expect(dialog).not.toBeInTheDocument();
});
