import {
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { holdResponseField } from "./browser-response-fixture.ts";
import { click, startPage } from "../../../__tests__/page-helper.ts";
import {
  mockChatThreadSnapshotResponse,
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
  context.mocks.api(chatThreadsContract.events, async ({ query, respond }) => {
    await tailGate;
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
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      });
      return response;
    },
  );
  context.mocks.api(chatThreadByIdContract.get, ({ respond }) => {
    return respond(200, {
      lastReadAt: null,
      cancellationRecoveryPending: false,
    });
  });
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
    markMissing: (delivery: Promise<void>) => {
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
  // A conversation missing from the synced list waits for its metadata, which
  // can name a hidden conversation. Open it from an already loaded app.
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
    live.markMissing(notFound.promise);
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
    // Only the metadata answer can rule out a hidden conversation.
    notFound.resolve();
    await screen.findByText(
      /thread not found|chat not found|conversation not found/i,
    );
    await waitFor(() => {
      expect(location.pathname).toBe("/chats/" + live.first.id);
    });
    expect(
      screen.getByRole("region", { name: "Chat thread" }),
    ).toHaveTextContent("Chat thread not found");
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
        computerUseHostId: null,
        cloudBrowserEnabled: false,
      });
    },
  );
  const page = await startPage({
    context,
    auth: pageOptions.auth,
    cachedChatThreadEvents: { snapshot: null, events: [] },
    path: "/chats/" + left.id + "?sidebar=" + right.id,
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
    expect(rightSignal.aborted).toBeFalsy();
    world.right.response.resolve();
    await usable(right.id);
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

test("chat-metadata-008 the side composer opens Connectors before canonical recovery of the failed primary", async () => {
  const session = await sideBySide(true);
  try {
    await Promise.all([
      session.left.request.promise,
      session.right.request.promise,
    ]);
    session.left.response.resolve();
    session.right.response.resolve();
    const side = await usable(right.id);
    const trigger = await within(side).findByLabelText("Connectors", {
      selector: "button",
    });
    await userEvent.click(trigger);
    const connectors = await screen.findByRole("dialog", {
      name: "Connectors",
    });
    await expect(
      findFastControl("button", "Add connectors", connectors),
    ).resolves.toBeEnabled();
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      expect(connectors).not.toBeInTheDocument();
    });
    expect(pane(left.id)).toBeUndefined();
    expect(screen.getAllByRole("region", { name: "Chat thread" })).toHaveLength(
      1,
    );
    session.canonical.resolve();
    await usable(left.id);
    await expect(usable(right.id)).resolves.toBeVisible();
  } finally {
    if (!session.canonical.settled()) {
      session.canonical.resolve();
    }
  }
});

test("A hidden conversation opened by its link stays open and current after the sidebar catches up", async () => {
  const visible = chatListThread(21, "Visible planning notes");
  const hidden = chatListThread(22, "Morning Brief");
  const renamed = "Morning Brief for Wednesday";
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 597,
    threads: [visible],
  });
  // Sidebar snapshots omit hidden threads; only later events can name one.
  let renameCommitted = false;
  context.mocks.api(chatThreadsContract.events, ({ query, respond }) => {
    const rename = chatListEvent(597, 2, "renamed", hidden.id, {
      title: renamed,
    });
    return respond(200, {
      events: renameCommitted && (query.sinceSeqId ?? 0) < 2 ? [rename] : [],
      hasMore: false,
    });
  });
  context.mocks.api(chatThreadMetadataContract.get, ({ params, respond }) => {
    if (params.id !== hidden.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    }
    return respond(200, {
      id: hidden.id,
      title: hidden.title,
      selectedModel: "claude-sonnet-5",
      serviceTier: null,
      modelSettings: {},
      pinnedAt: null,
      archived: false,
      hidden: true,
      muted: false,
      computerUseHostId: null,
      cloudBrowserEnabled: false,
    });
  });
  context.mocks.api(chatThreadByIdContract.get, ({ respond }) => {
    return respond(200, {
      lastReadAt: null,
      cancellationRecoveryPending: false,
    });
  });
  const app = await startPage({
    context,
    ...pageOptions,
    path: "/chats/" + hidden.id,
  });
  await app.ready;
  await findFastControl("link", visible.title!);
  await waitFor(() => {
    expect(document.title).toContain(hidden.title);
  });
  await expect(findComposerEditor()).resolves.toBeVisible();
  expect(queryFastControl("link", hidden.title!)).toBeNull();

  renameCommitted = true;
  const identity = pageOptions.auth!;
  context.mocks.ably.triggerOnChannel(
    "user-org:" + identity.user.id + ":" + identity.organization!.activeOrg!.id,
    "threadListChanged",
  );
  await waitFor(() => {
    expect(document.title).toContain(renamed);
  });
  expect(screen.queryByText("Chat thread not found")).toBeNull();
  expect(queryFastControl("link", renamed)).toBeNull();
  await expect(findComposerEditor()).resolves.toBeVisible();
});

/** Opens a hidden conversation, then lets a newer snapshot fold its change away. */
async function replaceSnapshotUnderHiddenConversation(
  change: "renamed" | "deleted",
) {
  const visible = chatListThread(23, "Visible planning notes");
  // Snapshots from an older API still carry hidden rows; the page ignores them.
  const hidden = chatListThread(24, "Morning Brief", { hidden: true });
  const renamed = "Morning Brief for Wednesday";
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 598,
    threads: [visible, hidden],
  });
  let replaced = false;
  context.mocks.api(chatThreadsContract.snapshot, ({ respond }) => {
    return respond(
      200,
      mockChatThreadSnapshotResponse(
        context,
        replaced
          ? {
              chatThreads: [visible],
              latestEventId: "d7000000-0000-4000-a000-000000598300",
              latestSeqId: 300,
            }
          : {
              chatThreads: [visible, hidden],
              latestEventId: "d7000000-0000-4000-a000-000000598001",
              latestSeqId: 1,
            },
      ),
    );
  });
  // More events than the page keeps make it adopt the newer snapshot, which
  // folded the hidden conversation's change away.
  const activity = Array.from({ length: 120 }, (_, index) => {
    return chatListEvent(598, index + 2, "sort_touched", visible.id, {
      createdAt: new Date(Date.UTC(2026, 7, 1, 2, 0, index)).toISOString(),
    });
  });
  context.mocks.api(chatThreadsContract.events, ({ query, respond }) => {
    const sinceSeqId = query.sinceSeqId ?? 0;
    return respond(200, {
      events: replaced
        ? activity.filter(({ seqId }) => {
            return seqId > sinceSeqId;
          })
        : [],
      hasMore: false,
    });
  });
  context.mocks.api(chatThreadMetadataContract.get, ({ params, respond }) => {
    if (params.id !== hidden.id || (replaced && change === "deleted")) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    }
    return respond(200, {
      id: hidden.id,
      title: replaced ? renamed : hidden.title,
      selectedModel: "claude-sonnet-5",
      serviceTier: null,
      modelSettings: {},
      pinnedAt: null,
      archived: false,
      hidden: true,
      muted: false,
      computerUseHostId: null,
      cloudBrowserEnabled: false,
    });
  });
  context.mocks.api(chatThreadByIdContract.get, ({ respond }) => {
    return respond(200, {
      lastReadAt: null,
      cancellationRecoveryPending: false,
    });
  });
  const app = await startPage({
    context,
    ...pageOptions,
    path: "/chats/" + hidden.id,
  });
  await app.ready;
  await findFastControl("link", visible.title!);
  await waitFor(() => {
    expect(document.title).toContain(hidden.title);
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();

  replaced = true;
  const identity = pageOptions.auth!;
  context.mocks.ably.triggerOnChannel(
    "user-org:" + identity.user.id + ":" + identity.organization!.activeOrg!.id,
    "threadListChanged",
  );
  return { renamed };
}

test("An open hidden conversation shows its new title when a newer sidebar snapshot folded the rename away", async () => {
  const { renamed } = await replaceSnapshotUnderHiddenConversation("renamed");
  await waitFor(() => {
    expect(document.title).toContain(renamed);
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("An open hidden conversation is not found once a newer sidebar snapshot folded its deletion away", async () => {
  await replaceSnapshotUnderHiddenConversation("deleted");
  await expect(
    screen.findByText(
      /thread not found|chat not found|conversation not found/i,
    ),
  ).resolves.toBeInTheDocument();
});
