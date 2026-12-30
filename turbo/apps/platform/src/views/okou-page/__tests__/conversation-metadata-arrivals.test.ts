import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatThreadMetadataContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { act, cleanup, screen, waitFor } from "@testing-library/react";

import { expect, test } from "vitest";
import { holdResponseField } from "./browser-response-fixture.ts";
import { click, startPage } from "../../../__tests__/page-helper.ts";
import { changeChatThreadList } from "../../../mocks/mock-helpers.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { chatListThread, chatListEvent } from "./chat-list-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
const context = testContext();
async function details(
  originalTitle?: string,
  tailGate?: Promise<void>,
  startPath?: string,
) {
  const first = chatListThread(19, "Original record"),
    newChat = chatListThread(20, "Recovered conversation");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 596,
    threads: originalTitle ? [] : [first],
  });
  let discovered = false;
  let missingList: Promise<void> | undefined;
  context.mocks.api(chatThreadsContract.events, async ({ query, respond }) => {
    await tailGate;
    await missingList;
    const event = chatListEvent(596, 2, "created", newChat.id, {
      title: newChat.title,
    });
    return respond(200, {
      events: discovered && (query.sinceSeqId ?? 0) < 2 ? [event] : [],
      hasMore: false,
    });
  });
  let missingResponse: Promise<void> | undefined;
  const missingRead = context.mocks.deferred<void>();
  context.mocks.api(
    chatThreadMetadataContract.get,
    async ({ params, respond }) => {
      const old = params.id === first.id;
      if (old && missingResponse) {
        if (!missingRead.settled()) {
          missingRead.resolve();
        }
        await missingResponse;
        return respond(404, {
          error: {
            code: "NOT_FOUND",
            message: "This conversation is no longer available",
          },
        });
      }
      const title = old ? (originalTitle ?? first.title) : newChat.title;
      const response = respond(200, {
        id: params.id,
        title,
        selectedModel: "claude-sonnet-5",
        serviceTier: null,
        modelSettings: {},
        pinnedAt: null,
        archived: false,
        muted: false,
        workspace: null,
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      });
      return response;
    },
  );
  const app = await startPage({
    context,
    ...pageOptions,
    path: startPath ?? "/chats/" + first.id,
  });
  function announce() {
    discovered = true;
    const identity = pageOptions.auth!;
    context.mocks.ably.triggerOnChannel(
      "user-org:" +
        identity.user.id +
        ":" +
        identity.organization!.activeOrg!.id,
      "threadListChanged",
    );
  }
  return {
    first,
    newChat,
    app,
    announce,
    openFirst() {
      act(() => {
        history.pushState(null, "", "/chats/" + first.id);
        window.dispatchEvent(new PopStateEvent("popstate"));
      });
    },
    missingRead,
    markMissing: (delivery: Promise<void>, list: Promise<void>) => {
      missingList = list;
      missingResponse = delivery;
    },
  };
}
test("chat-metadata-002 A newly announced conversation can be opened by its synchronized title without renaming the original", async () => {
  const live = await details();
  await live.app.ready;
  const original = await findFastControl("link", live.first.title!);
  expect(queryFastControl("link", live.newChat.title!)).toBeNull();
  live.announce();
  const target = await findFastControl("link", live.newChat.title!);
  click(target);
  await waitFor(() => {
    expect(document.title).toContain(live.newChat.title);
    expect(location.pathname).toBe("/chats/" + live.newChat.id);
  });
  expect(target).toHaveAttribute("aria-current", "page");
  expect(original).toHaveTextContent(live.first.title!);
  await expect(findComposerEditor()).resolves.toBeVisible();
});

test("A late startup list cannot replace a newer conversation title from realtime", async () => {
  const thread = chatListThread(24, "Initial notes");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 601,
    threads: [thread],
  });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(chatThreadsContract.events, async ({ respond }) => {
    if (!started.settled()) {
      started.resolve();
      await release.promise;
      return respond(200, { events: [], hasMore: false });
    }
    return respond(200, {
      events: [
        chatListEvent(601, 2, "renamed", thread.id, {
          title: "Reviewed notes",
        }),
      ],
      hasMore: false,
    });
  });
  const app = await startPage({ context, ...pageOptions, path: "/" });
  await app.content;
  await started.promise;
  await findFastControl("link", "Initial notes");
  changeChatThreadList();
  await findFastControl("link", "Reviewed notes");
  release.resolve();
  await app.ready;
  expect(queryFastControl("link", "Reviewed notes")).toBeInTheDocument();
  expect(queryFastControl("link", "Initial notes")).toBeNull();
});

test("Replacing an app while a chat is loading gives the next workspace its own conversation list", async () => {
  const original = createTestRuntime(context);
  const next = createTestRuntime(context);
  const old = chatListThread(21, "Former workspace");
  const current = chatListThread(21, "Current workspace");
  const firstGate = context.mocks.deferred<void>();
  const replied = context.mocks.deferred<void>();
  const { pageOptions: firstOptions } = installContinuityWorkspace(original, {
    caseId: 602,
    threads: [old],
    chatListRemoteGate: firstGate.promise,
  });
  const pending = context.mocks.deferred<AbortSignal>();
  context.mocks.api(
    chatThreadMetadataContract.get,
    async ({ request, respond }) => {
      pending.resolve(request.signal);
      await firstGate.promise;
      replied.resolve();
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Former chat" },
      });
    },
  );
  const first = await startPage({
    context: original,
    auth: firstOptions.auth,
    cachedChatThreadEvents: { snapshot: null, events: [] },
    path: "/chats/" + old.id,
  });
  const request = await pending.promise;
  original.dispose();
  await expect(first.ready).rejects.toMatchObject({ name: "AbortError" });
  expect(request.aborted).toBeTruthy();
  cleanup();
  const { pageOptions: nextOptions } = installContinuityWorkspace(next, {
    caseId: 603,
    threads: [current],
  });
  const second = await startPage({
    context: next,
    ...nextOptions,
    path: "/chats/" + current.id,
  });
  await second.ready;
  firstGate.resolve();
  await replied.promise;
  expect(document.title).toContain("Current workspace");
  await findFastControl("link", /Current workspace/);
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
  expect(queryFastControl("link", "Former workspace")).toBeNull();
});

test("A chat opened from a link keeps refreshing the sidebar after leaving its page", async () => {
  const live = await details("Release notes", undefined, "/workflows");
  await live.app.ready;
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    chatThreadsContract.events,
    async ({ request, respond }) => {
      started.resolve(request.signal);
      await release.promise;
      return respond(200, {
        events: [
          chatListEvent(596, 2, "created", live.newChat.id, {
            title: live.newChat.title,
          }),
        ],
        hasMore: false,
      });
    },
  );
  live.openFirst();
  const refresh = await started.promise;
  await waitFor(() => {
    expect(document.title).toContain("Release notes");
  });
  click(await findFastControl("link", /^New chat/));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  await findComposerEditor();
  expect(refresh.aborted).toBeFalsy();
  release.resolve();
  await findFastControl("link", live.newChat.title!);
  expect(location.pathname).toBe("/");
});

function holdTitle(late: string) {
  return holdResponseField(
    context,
    (url, value) => {
      return url.pathname.endsWith("/metadata") && value === late;
    },
    "title",
  );
}
test.each([
  [
    "chat-metadata-001 A conversation selected during an outstanding metadata read keeps its own heading",
    true,
  ],
  [
    "A selected conversation keeps its heading while its predecessor is withheld",
    false,
  ],
] as const)("%s", async (_name, deliver) => {
  const late = "Archived expedition";
  const { received, release, consumed } = holdTitle(late);
  // Start the metadata race from an already loaded app.
  const live = await details(late, undefined, "/workflows");
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeVisible();
  live.openFirst();
  await received.promise;
  live.announce();
  click(await findFastControl("link", live.newChat.title!));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + live.newChat.id);
    expect(document.title).toContain(live.newChat.title);
  });
  if (deliver) {
    await act(async () => {
      release.resolve();
      await consumed.promise;
    });
  }
  expect(document.title).not.toContain(late);
  expect(document.title).toContain(live.newChat.title);
  const editor = await findComposerEditor();
  expect(editor).toBeVisible();
  expect(editor).toHaveAttribute("contenteditable", "true");
});

test.each(["deliver", "withhold"] as const)(
  "Returning from Workflows keeps the abandoned conversation out of the pending and confirmed missing states (%s)",
  async (delivery) => {
    const stale = "Superseded field notes";
    const held = holdTitle(stale);
    const live = await details(stale, undefined, "/workflows");
    await expect(
      screen.findByRole("heading", { name: "Workflows" }),
    ).resolves.toBeVisible();
    live.openFirst();
    await held.received.promise;
    click(await findFastControl("link", "Workflows"));
    await waitFor(() => {
      expect(document.title).toBe("Workflows | Okou");
    });
    if (delivery === "deliver") {
      await act(async () => {
        held.release.resolve();
        await held.consumed.promise;
      });
    }
    expect(document.title).toBe("Workflows | Okou");
    const notFound = context.mocks.deferred<void>();
    const list = context.mocks.deferred<void>();
    live.markMissing(notFound.promise, list.promise);
    act(() => {
      history.back();
    });
    await live.missingRead.promise;
    await waitFor(() => {
      expect(location.pathname).toBe("/chats/" + live.first.id);
      expect(screen.queryByRole("heading", { name: "Workflows" })).toBeNull();
    });
    expect(screen.queryByRole("region", { name: "Chat thread" })).toBeNull();
    expect(screen.queryByText(stale)).toBeNull();
    // A complete list settles the miss even while the metadata read is pending.
    list.resolve();
    await screen.findByText(
      /thread not found|chat not found|conversation not found/i,
    );
    await waitFor(() => {
      expect(location.pathname).toBe("/chats/" + live.first.id);
    });
    expect(
      screen.getByRole("region", { name: "Chat thread" }),
    ).toHaveTextContent("Chat thread not found");
    notFound.resolve();
    expect(document.title).not.toContain(stale);
    click(await findFastControl("link", "Workflows"));
    await expect(
      screen.findByRole("heading", { name: "Workflows" }),
    ).resolves.toBeVisible();
    expect(document.title).toBe("Workflows | Okou");
  },
);

test("An outstanding metadata body supplies the original conversation title while the route is still selected", async () => {
  const late = "Coastal navigation archive";
  const held = holdTitle(late);
  const tail = context.mocks.deferred<void>();
  await details(late, tail.promise);
  await held.received.promise;
  expect(document.title).not.toContain(late);
  held.release.resolve();
  await held.consumed.promise;
  await waitFor(() => {
    expect(document.title).toContain(late);
  });
  await expect(findComposerEditor()).resolves.toBeVisible();
});

const left = Object.freeze(continuityThread(179, 1, "Quarterly review"));
const right = Object.freeze(continuityThread(179, 2, "Supplier notes"));
function pane(id: string) {
  return screen.queryAllByRole("region", { name: "Chat thread" }).find((el) => {
    return el.dataset.chatThreadContainerId === id;
  });
}
function usable(id: string) {
  return waitFor(() => {
    const element = pane(id);
    if (!element) {
      throw new Error("Missing conversation " + id);
    }
    const editor = element.querySelector('[contenteditable="true"]');
    expect(editor).toBeVisible();
    expect(editor).not.toHaveAttribute("aria-disabled", "true");
    return element;
  });
}
async function sideBySide(failPrimary = false) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const canonical = context.mocks.deferred<void>();
  const gates = new Map(
    [left, right].map((t) => {
      return [
        t.id,
        {
          request: context.mocks.deferred<AbortSignal>(),
          response: context.mocks.deferred<void>(),
        },
      ] as const;
    }),
  );
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 179,
    threads: [left, right],
    chatListRemoteGate: canonical.promise,
  });
  context.mocks.api(
    chatThreadMetadataContract.get,
    async ({ params, request, respond }) => {
      const gate = gates.get(params.id);
      if (!gate) {
        throw new Error("Unconfigured conversation");
      }
      if (!gate.request.settled()) {
        gate.request.resolve(request.signal);
      }
      await gate.response.promise;
      if (params.id === left.id && failPrimary && !canonical.settled()) {
        return respond(503, {
          error: {
            code: "UNAVAILABLE",
            message: "Quarterly metadata unavailable",
          },
        });
      }
      const row = params.id === left.id ? left : right;
      return respond(200, {
        id: row.id,
        title: row.title,
        selectedModel: row.selectedModel,
        modelSettings: {},
        serviceTier: null,
        pinnedAt: null,
        archived: false,
        muted: false,
        workspace: null,
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      });
    },
  );
  const page = await startPage({
    context,
    auth: pageOptions.auth,
    cachedChatThreadEvents: { snapshot: null, events: [] },
    path: "/chats/" + left.id + "?pnl_type=chat&pnl_threadId=" + right.id,
    featureSwitches: {
      [FeatureSwitchKey.WorkspacePanelToggle]: true,
      [FeatureSwitchKey.KeepPanelOnNavigation]: true,
    },
  });
  return {
    page,
    canonical,
    left: gates.get(left.id)!,
    right: gates.get(right.id)!,
  };
}
test("chat-metadata-009 The primary and side composers become usable when their own metadata arrives", async () => {
  const world = await sideBySide();
  try {
    const [, rightSignal] = await Promise.all([
      world.left.request.promise,
      world.right.request.promise,
    ]);
    world.left.response.resolve();
    await world.page.content;
    await usable(left.id);
    expect(pane(right.id)).toBeUndefined();
    const pin = "Keep panel open when switching chats or pages";
    const toggle = "Toggle right panel";
    click(await findFastControl("button", pin));
    click(await findFastControl("button", toggle));
    expect(location.search).toContain("pnl_collapsed=1");
    click(await findFastControl("button", toggle));
    expect(location.search).not.toContain("pnl_collapsed");
    expect(location.search).toContain("pnl_pinned=1");
    expect(rightSignal.aborted).toBeFalsy();
    world.right.response.resolve();
    await usable(right.id);
    await expect(findFastControl("button", pin)).resolves.toHaveAttribute(
      "aria-pressed",
      "true",
    );
    expect(pane(left.id)).toBeVisible();
    await waitFor(() => {
      expect(document.title).toContain("Quarterly review");
    });
    world.canonical.resolve();
    await world.page.ready;
  } finally {
    if (!world.canonical.settled()) {
      world.canonical.resolve();
    }
    for (const gate of [world.left, world.right]) {
      if (!gate.response.settled()) {
        gate.response.resolve();
      }
    }
  }
});

test.each(["primary", "side"] as const)(
  "A hidden conversation in a cached list and metadata is not found by its %s link",
  async (target) => {
    const visible = chatListThread(21, "Visible planning notes");
    const hidden = chatListThread(22, "Morning Brief", { hidden: true });
    const drafts: string[] = [];
    const { pageOptions } = installContinuityWorkspace(context, {
      caseId: 597,
      threads: [visible, hidden],
      beforeDraftResponse: (id) => {
        drafts.push(id);
        return Promise.resolve();
      },
    });
    const app = await startPage({
      context,
      ...pageOptions,
      path:
        target === "primary"
          ? "/chats/" + hidden.id
          : "/chats/" + visible.id + "?pnl_type=chat&pnl_threadId=" + hidden.id,
    });
    await app.ready;
    await screen.findByText("Chat thread not found");
    await findFastControl("link", visible.title!);
    expect(queryFastControl("link", hidden.title!)).toBeNull();
    expect(document.title).not.toContain(hidden.title);
    expect(drafts).not.toContain(hidden.id);
    expect(pane(hidden.id)).toHaveTextContent("Chat thread not found");
    expect(
      pane(hidden.id)?.querySelector('[contenteditable="true"]'),
    ).toBeNull();
    if (target === "side") {
      await usable(visible.id);
    }
  },
);

test("A visibility change removes the current conversation, its composer and title", async () => {
  const visible = chatListThread(23, "Visible planning notes");
  const current = chatListThread(24, "Morning Brief");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 598,
    threads: [visible, current],
  });
  let hidden = false;
  context.mocks.api(chatThreadsContract.events, ({ query, respond }) => {
    const hide = chatListEvent(598, 2, "sort_touched", current.id, {
      hidden: true,
    });
    return respond(200, {
      events: hidden && (query.sinceSeqId ?? 0) < 2 ? [hide] : [],
      hasMore: false,
    });
  });
  const app = await startPage({
    context,
    ...pageOptions,
    path: "/chats/" + current.id,
  });
  await app.ready;
  await usable(current.id);
  await findFastControl("link", current.title!);
  expect(document.title).toContain(current.title);
  hidden = true;
  const identity = pageOptions.auth!;
  context.mocks.ably.triggerOnChannel(
    "user-org:" + identity.user.id + ":" + identity.organization!.activeOrg!.id,
    "threadListChanged",
  );
  await screen.findByText("Chat thread not found");
  await findFastControl("link", visible.title!);
  expect(queryFastControl("link", current.title!)).toBeNull();
  expect(document.title).not.toContain(current.title);
  expect(document.querySelector('[contenteditable="true"]')).toBeNull();
});
