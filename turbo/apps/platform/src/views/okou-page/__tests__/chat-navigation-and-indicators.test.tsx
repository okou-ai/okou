import {
  chatEventsContract,
  chatSearchContract,
  chatThreadEventsContract,
  chatThreadPinContract,
  chatThreadPinOrderContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  mockClerkSessionTransitioning,
  mockedClerk,
} from "../../../__tests__/mock-auth.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { ApiError } from "../../../lib/api-error.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import { changeChatIndicators } from "../../../mocks/mock-helpers.ts";
import {
  testContext,
  type TestContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { thinkingBrandMotionImg } from "../platform-assets.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../sidebar-breakpoint.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
  type MockChatEventInput,
} from "./chat-event-test-helpers.ts";
import {
  chatListAuth,
  chatListThread,
  installActiveChatBoundaries,
  installChatListStream,
  sidebarThreadLinks,
  sidebarThreadTitles,
} from "./chat-list-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findButton,
  promptEvent,
  publishRunUpdate,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { completedMarkdownReply } from "./markdown-page-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";

const context = testContext();

test("The chat home lists the compliance statuses", async () => {
  context.mocks.browser.matchMedia((query) => {
    return [SIDEBAR_DESKTOP_MEDIA_QUERY, "(min-width: 1280px)"].includes(query);
  });

  await setupPage({ context, path: "/" });

  const compliance = await screen.findByRole("region", {
    name: "Okou’s compliance, built for your trust",
  });
  expect(
    [...compliance.querySelectorAll("li")].map((item) => {
      // Each item names the framework, then its status.
      return [...item.querySelectorAll(":scope > span > span")].map((part) => {
        return part.textContent?.trim();
      });
    }),
  ).toStrictEqual([
    ["SOC 2 Type II", "In progress"],
    ["CCPA / CPRA", "Compliant"],
    ["GDPR", "Compliant"],
    ["HIPAA", "Aligned"],
    ["ISO/IEC 27001", "Aligned"],
  ]);
  expect(queryAllByRoleFast("button", compliance)).toStrictEqual([]);
});

async function searchFixture() {
  const keywords = new Set<string>();
  context.mocks.api(chatSearchContract.search, ({ query, respond }) => {
    keywords.add(query.keyword);
    return respond(200, {
      results: [
        {
          chatThreadId: context.resourceId,
          matchedRanges: [{ start: 0, end: query.keyword.length }],
          matchedMessage: {
            role: "assistant",
            chatThreadId: context.resourceId,
            content: query.keyword + " in the operations ledger",
            createdAt: "2026-06-03T12:00:00Z",
            seqId: 2,
            runId: null,
          },
        },
      ],
    });
  });
  await setupPage({
    context,
    path: completedMarkdownReply(context, "Review the ledger"),
  });
  await screen.findByText("Review the ledger");
  return keywords;
}

async function openSearch() {
  click(await findAction("button", "Search workspace"));
  const dialog = await screen.findByRole("dialog");
  return within(dialog).getByRole("combobox");
}

test("chat-search-debounce-001 only the settled number reaches workspace message search", async () => {
  const keywords = await searchFixture();
  const input = await openSearch();
  for (const value of ["3", "32", "320", "3205", "32059"]) {
    fireEvent.change(input, { target: { value } });
  }
  const result = await screen.findByLabelText("32059 in the operations ledger");
  expect(result).toHaveTextContent("32059 in the operations ledger");
  expect(keywords).toStrictEqual(new Set(["32059"]));
});

const { installRunChat } = createChatRunFixtures(context);
const RUN_ID = "a0000000-0000-4000-a000-000000000e41";
const PROMPT = "Verify event data collection.";

function thinkingIndicator(): HTMLElement | null {
  return document.querySelector<HTMLElement>("[data-thinking-indicator]");
}

test("Show the brand thinking artwork during a run", async () => {
  const chatEvents: MockChatEventInput[] = [];
  const activeRunIds: string[] = [];
  installRunChat({ chatEvents, activeRunIds });
  const sent = context.mocks.deferred<string>();
  const accepted = context.mocks.deferred<void>();
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    sent.resolve(body.clientEventId ?? "");
    await accepted.promise;
    return respond(201, {
      threadId: body.threadId ?? "",
      createdAt: "2026-11-21T10:01:00.000Z",
    });
  });
  await setupPage({ context, path: RUN_PATH });
  await readyChat();

  await sendText(PROMPT);
  const clientEventId = await sent.promise;

  await waitFor(() => {
    expect(thinkingIndicator()).toHaveTextContent("Thinking...");
  });
  const artwork = thinkingIndicator()?.querySelector("[aria-hidden] img");
  expect(artwork).toHaveAttribute("src", thinkingBrandMotionImg);
  expect(artwork).toHaveAttribute("alt", "");

  accepted.resolve();
  chatEvents.push(
    promptEvent({ id: clientEventId, runId: RUN_ID, seqId: 1, text: PROMPT }),
  );
  activeRunIds.push(RUN_ID);
  publishRunUpdate();
  changeChatIndicators();
  await expect(findButton("Stop")).resolves.toBeVisible();

  chatEvents.push(
    assistantEvent({
      id: "collection-answer",
      runId: RUN_ID,
      seqId: 2,
      text: "Event data collection is verified.",
    }),
    completedEvent({ id: "collection-complete", runId: RUN_ID, seqId: 3 }),
  );
  activeRunIds.splice(0);
  publishRunUpdate();
  changeChatIndicators();

  await expect(
    screen.findByText("Event data collection is verified."),
  ).resolves.toBeInTheDocument();
  await expect(findButton("Send")).resolves.toBeVisible();
});

async function arrangePinList() {
  const rows = [
    "First pin",
    "Hidden archive",
    "Last pin",
    "Regular thread",
  ].map((name, i) => {
    return chatListThread(
      i + 1,
      name,
      i === 3
        ? {}
        : {
            pinOrder: "a" + i,
            pinnedAt: "2026-06-17T12:00:00Z",
            archived: i === 1,
          },
    );
  });
  installChatListStream(context, { caseId: 81, snapshot: rows });
  installActiveChatBoundaries(context);
  await setupPage({ context, auth: chatListAuth(81), path: "/?compose=1" });
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "First pin",
      "Last pin",
      "Regular thread",
    ]);
  });
  return rows;
}

async function pinListAction(id: string, label: string) {
  const link = sidebarThreadLinks().find((node) => {
    return node.dataset.sidebarChatThreadId === id;
  })!;
  const row = link.closest<HTMLElement>("[data-sidebar-chat-thread-row-id]")!;
  const user = userEvent.setup({ delay: null });
  await user.click(await findFastControl("button", "Open chat menu", row));
  const choice = await waitFor(() => {
    const item = queryAllByRoleFast("menuitem").find((node) => {
      return node.textContent?.includes(label);
    });
    expect(item).toBeDefined();
    return item!;
  });
  await user.click(choice);
}

test("sidebar-pin-order-003 Moving the last visible pin up crosses the archived rank without revealing the archived conversation", async () => {
  context.mocks.api(chatThreadPinOrderContract.reorder, ({ respond }) => {
    return respond(204);
  });
  const rows = await arrangePinList();
  await pinListAction(rows[2]!.id, "Move up");
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "Last pin",
      "First pin",
      "Regular thread",
    ]);
  });
});

test("sidebar-pin-order-006 Pinning a regular conversation places it ahead of the earliest pin while the server confirmation is withheld", async () => {
  const waiting = context.mocks.deferred<void>(),
    sent = context.mocks.deferred<{ id: string; rank: string | undefined }>();
  context.mocks.api(
    chatThreadPinContract.pin,
    async ({ params, query, respond }) => {
      sent.resolve({ id: params.id, rank: query?.pinOrder });
      await waiting.promise;
      return respond(204);
    },
  );
  const rows = await arrangePinList();
  await pinListAction(rows[3]!.id, "Pin");
  const received = await sent.promise;
  expect(received.id).toBe(rows[3]!.id);
  expect(typeof received.rank).toBe("string");
  expect(received.rank! < "a0").toBeTruthy();
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "Regular thread",
      "First pin",
      "Last pin",
    ]);
  });
});

async function openUnreadHistory() {
  click(await findFastControl("button", "Open chat list menu"));
  click(
    await waitFor(() => {
      const item = queryAllByRoleFast("menuitemradio").find((element) => {
        return element.textContent?.includes("Unread");
      });
      if (!item) {
        throw new Error("Unread filter unavailable");
      }
      return item;
    }),
  );
  await screen.findByText("No unread chats");
}

async function refreshUnreadHistory(outcome: "available" | "upgrade required") {
  const title = "Field station inventory";
  const marked = continuityThread(812, 1, title);
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 812,
    threads: [marked],
  });
  const admitted = context.mocks.deferred<void>();
  const delivery = context.mocks.deferred<void>();
  let refreshing = false;
  context.mocks.http.get(
    "*" + chatThreadsContract.indicators.path,
    async () => {
      if (!refreshing) {
        return HttpResponse.json({ threads: {}, unreadAt: {} });
      }
      if (!admitted.settled()) {
        admitted.resolve();
      }
      await delivery.promise;
      if (outcome === "upgrade required") {
        return HttpResponse.json(
          {
            error: {
              message: "Inventory indicators require an upgrade",
              code: "REQUEST_FAILED",
            },
          },
          { status: 426 },
        );
      }
      return HttpResponse.json({
        threads: { [marked.id]: "unread" },
        unreadAt: { [marked.id]: marked.updatedAt },
      });
    },
  );
  await setupPage({
    ...pageOptions,
    context,
    path: "/",
  });
  await openUnreadHistory();
  refreshing = true;
  changeChatIndicators();
  try {
    await admitted.promise;
    expect(screen.getByText("No unread chats")).toBeVisible();
    expect(screen.queryByText(title)).toBeNull();
  } finally {
    delivery.resolve();
  }
  return title;
}

test("A held indicators refresh can deliver the newly unread conversation", async () => {
  const title = await refreshUnreadHistory("available");
  await expect(screen.findByText(title)).resolves.toBeVisible();
});

test("message-port-018 Unread history indicators 426 aborts and reloads without logging an API error", async () => {
  const reload = vi.spyOn(window.location, "reload");
  const browserErrors = vi.spyOn(console, "error");
  const title = await refreshUnreadHistory("upgrade required");
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(screen.queryByText(title)).toBeNull();
  const apiErrors = browserErrors.mock.calls.flat().filter((value: unknown) => {
    return value instanceof ApiError;
  });
  expect(apiErrors).toStrictEqual([]);
});

const destinationTarget = "/chats/1fe33471-7edb-49ae-8cf0-2d566393935c";

async function readTranscript(
  owner: TestContext,
  host: string,
  markdown: string,
) {
  mockChatLifecycle(owner, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "case-reference",
        seqId: 1,
        runId: "650f553e-6f86-4811-acb4-a2566a46f357",
        text: markdown,
      }),
    ],
  });
  await setupPage({ context: owner, path: RUN_PATH, host });
}

test.each([
  ["staging-app.omby.ai", "https://staging-app.omby.ai"],
  ["localhost", "http://localhost"],
])(
  "chat-thread-link-001 A transcript on %s recognizes production, relative, and current-origin chat destinations",
  async (host, origin) => {
    await readTranscript(
      context,
      host,
      `[Production](https://APP.OKOU.AI:443${destinationTarget}/) · [Local page](${origin}${destinationTarget}) · [Same app](${destinationTarget}/)`,
    );
    for (const label of ["Production", "Local page", "Same app"]) {
      await expect(
        screen.findByLabelText("Open chat " + label),
      ).resolves.toHaveAttribute("href", destinationTarget);
    }
  },
);

test("chat-thread-link-002 Links in a reply retain both the view query and the chosen fragment", async () => {
  const first = destinationTarget + "?tab=files#review";
  const second = destinationTarget + "#notes";
  await readTranscript(
    context,
    "localhost",
    `[Review files](https://app.okou.ai${first}) then [Notes](${second})`,
  );
  await expect(
    screen.findByLabelText("Open chat Review files"),
  ).resolves.toHaveAttribute("href", first);
  await expect(
    screen.findByLabelText("Open chat Notes"),
  ).resolves.toHaveAttribute("href", second);
});

test("a bare chat thread URL followed by CJK punctuation renders as a chat link without swallowing the note", async () => {
  const fullUrl = `https://app.okou.ai${destinationTarget}`;
  await readTranscript(context, "localhost", `详见：${fullUrl}（上下文）`);
  const link = await screen.findByLabelText(`Open chat ${fullUrl}`);
  expect(link).toHaveAttribute("href", destinationTarget);
  expect(link.closest("p")?.textContent).toContain("（上下文）");
});

function feeds() {
  const thread = chatListThread(17, "Release review");
  const witness = chatListThread(18, "Build in progress");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 917,
    threads: [thread, witness],
  });
  return {
    thread,
    witness,
    user: pageOptions.auth.user,
    start: () => {
      return setupPage({
        context,
        ...pageOptions,
        path: "/",
      });
    },
  };
}

const notify = () => {
  return context.mocks.ably.trigger("chatIndicatorsChanged", {});
};

test("sidebar-controls-010 A finished chat opens from cache while badges refresh independently", async () => {
  const { thread, witness, start } = feeds();
  const rows = mockChatEventRows(
    normalizeMockChatEvents(
      [
        {
          role: "user" as const,
          content: "Review the release",
          seqId: 1,
          runId: crypto.randomUUID(),
          id: crypto.randomUUID(),
          createdAt: "2026-09-16T10:12:00Z",
        },
      ],
      thread.id,
    ),
  );
  let running = false;
  const startup = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  const nextFinish = context.mocks.deferred<void>();
  context.mocks.api(
    chatThreadEventsContract.catchUp,
    async ({ body, respond }) => {
      const events = Object.fromEntries(
        body.map(([id]) => {
          return [id, []];
        }),
      );
      if (!startup.settled()) {
        startup.resolve();
      } else if (Object.hasOwn(events, thread.id)) {
        if (!started.settled()) {
          started.resolve();
          await release.promise;
          return respond(200, {
            events: { ...events, [thread.id]: rows },
            notFoundThreads: [],
          });
        }
        if (!nextFinish.settled()) {
          nextFinish.resolve();
        }
      }
      return respond(200, { events, notFoundThreads: [] });
    },
  );
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: running ? { [witness.id]: "active" } : {},
      unreadAt: {},
    });
  });
  await start();
  await screen.findByText(thread.title!);
  await startup.promise;
  try {
    context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
    await started.promise;
    running = true;
    notify();
    await waitFor(() => {
      return expect(
        threadLinkByTitle("Build in progress"),
      ).toHaveAccessibleName("Build in progress Running");
    });
  } finally {
    release.resolve();
  }
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  await nextFinish.promise;

  // Withhold fresh history so only the background catch-up can supply the message.
  const remote = context.mocks.deferred<void>();
  context.mocks.api(chatThreadEventsContract.rows, async ({ respond }) => {
    await remote.promise;
    return respond(200, {
      rows: [],
      cursor: { lastEventId: rows[0].id, lastSeqId: rows[0].seqId },
      hasMore: false,
    });
  });
  click(threadLinkByTitle("Release review"));
  await expect(
    screen.findByText("Review the release"),
  ).resolves.toBeInTheDocument();
});

test("sidebar-controls-012 A burst received during an unsuccessful leading refresh still exposes the latest unread chat", async () => {
  const { thread, witness, start } = feeds();
  const begun = context.mocks.deferred<void>(),
    held = context.mocks.deferred<void>();
  const latest = context.mocks.deferred<void>();
  const releaseLatest = context.mocks.deferred<void>();
  let mode: "quiet" | "leading" | "latest" = "quiet";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading") {
      begun.resolve();
      await held.promise;
      return respond(503, {
        error: { code: "UNAVAILABLE", message: "Leading response unavailable" },
      });
    }
    if (mode === "latest" && !latest.settled()) {
      latest.resolve();
      await releaseLatest.promise;
    }
    return respond(
      200,
      mode === "latest"
        ? {
            threads: { [thread.id]: "unread" },
            unreadAt: { [thread.id]: thread.updatedAt },
          }
        : { threads: { [witness.id]: "active" }, unreadAt: {} },
    );
  });
  try {
    await start();
    await screen.findByText(thread.title!);
    const link = threadLinkByTitle(thread.title!);
    expect(link).toHaveAccessibleName("Release review");
    await waitFor(() => {
      return expect(
        threadLinkByTitle("Build in progress"),
      ).toHaveAccessibleName("Build in progress Running");
    });
    mode = "leading";
    notify();
    await begun.promise;
    mode = "latest";
    for (let i = 0; i < 20; i++) {
      notify();
    }
    expect(link).toHaveAccessibleName("Release review");
    held.resolve();
    await latest.promise;
    await screen.findByText("Leading response unavailable");
    expect(threadLinkByTitle(witness.title!)).toHaveAccessibleName(
      "Build in progress Running",
    );
    releaseLatest.resolve();
    await waitFor(() => {
      return expect(link).toHaveAccessibleName("Release review Unread");
    });
    expect(threadLinkByTitle(witness.title!)).toHaveAccessibleName(
      "Build in progress",
    );
  } finally {
    if (!releaseLatest.settled()) {
      releaseLatest.resolve();
    }
    if (!held.settled()) {
      held.resolve();
    }
  }
});

test("message-port-033 Unread and read-cursor updates leave the transcript alone until its next message arrives", async () => {
  const notes = continuityThread(922, 1, "Transit log");
  const flagged = continuityThread(922, 2, "Permit review");
  const labels = ["Train arrived", "Inspector signed"];
  const rows = mockChatEventRows(
    normalizeMockChatEvents(
      labels.map((content, index) => {
        return {
          role: "user" as const,
          content,
          seqId: index + 1,
          runId: crypto.randomUUID(),
          id: crypto.randomUUID(),
          createdAt: "2026-09-16T10:12:00Z",
        };
      }),
      notes.id,
    ),
  );
  const ws = installContinuityWorkspace(context, {
    caseId: 922,
    threads: [notes, flagged],
    chatEventRows: rows.slice(0, 1),
  });
  let unread = false;
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: unread ? { [flagged.id]: "unread" } : {},
      unreadAt: unread ? { [flagged.id]: flagged.updatedAt } : {},
    });
  });
  const batches: string[][] = [];
  const startup = context.mocks.deferred<void>();
  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    batches.push(
      body
        .map(([id]) => {
          return id;
        })
        .sort(),
    );
    if (!startup.settled()) {
      startup.resolve();
    }
    return respond(200, {
      events: Object.fromEntries(
        body.map(([id]) => {
          return [id, []];
        }),
      ),
      notFoundThreads: [],
    });
  });
  await setupPage({
    ...ws.pageOptions,
    context,
    path: "/chats/" + notes.id,
  });
  await screen.findByText("Train arrived");
  const permit = threadLinkByTitle("Permit review");
  unread = true;
  notify();
  await waitFor(() => {
    return expect(permit).toHaveAccessibleName("Permit review Unread");
  });
  unread = false;
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: flagged.id,
    readThroughSeqId: 1,
  });
  await waitFor(() => {
    return expect(permit).toHaveAccessibleName("Permit review");
  });
  await startup.promise;
  const topic = "chatThreadMessageCreated:" + notes.id;
  expect(screen.queryByText("Inspector signed")).toBeNull();
  ws.setChatEventRows(rows);
  context.mocks.ably.trigger(topic, { threadId: notes.id });
  await expect(
    screen.findByText("Inspector signed"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Train arrived")).toBeInTheDocument();
  expect(batches).toStrictEqual([[notes.id, flagged.id].sort()]);
});

async function finishBuild(beforeDenial?: () => Promise<void>) {
  const { thread, witness, start, user } = feeds();
  const credentials: (string | null)[] = [];
  let running = true;
  context.mocks.api(
    chatThreadsContract.indicators,
    async ({ request, respond }) => {
      if (running) {
        return respond(200, {
          threads: { [thread.id]: "unread", [witness.id]: "active" },
          unreadAt: { [thread.id]: thread.updatedAt },
        });
      }
      const credential = request.headers.get("authorization");
      credentials.push(credential);
      if (credential === "Bearer renewed") {
        return respond(200, { threads: {}, unreadAt: {} });
      }
      await beforeDenial?.();
      return respond(401, {
        error: { code: "UNAUTHORIZED", message: "Not authenticated" },
      });
    },
  );
  await start();
  const review = () => {
    return threadLinkByTitle(thread.title!);
  };
  const build = () => {
    return threadLinkByTitle(witness.title!);
  };
  await waitFor(() => {
    expect(review()).toHaveAccessibleName("Release review Unread");
    expect(build()).toHaveAccessibleName("Build in progress Running");
  });
  running = false;
  const markRead = async () => {
    context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
      threadId: thread.id,
      lastReadAt: thread.updatedAt,
    });
    await waitFor(() => {
      expect(review()).toHaveAccessibleName("Release review");
    });
  };
  const renew = () => {
    context.mocks.clerk().user(user, { token: "renewed" });
  };
  return { build, credentials, markRead, review, thread, renew };
}

test("an unmarked 401 pauses queued and new indicator pushes until the credential changes", async () => {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const { build, credentials, markRead, review, thread, renew } =
    await finishBuild(async () => {
      if (!started.settled()) {
        started.resolve();
        await release.promise;
      }
    });
  notify();
  await started.promise;
  try {
    await markRead();
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(reports).toMatchObject([{ error: { status: 401 } }]);
  });
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  notify();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: null,
  });
  await waitFor(() => {
    expect(review()).toHaveAccessibleName("Release review Unread");
  });
  expect(build()).toHaveAccessibleName("Build in progress Running");
  renew();
  act(() => {
    context.mocks.clerk().stateChanged();
  });
  await waitFor(() => {
    expect(build()).toHaveAccessibleName("Build in progress");
  });
  expect(credentials).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
});

test("a late 401 cannot suspend credentials renewed while the indicator request was in flight", async () => {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const { build, credentials, renew } = await finishBuild(async () => {
    started.resolve();
    await release.promise;
  });
  notify();
  await started.promise;
  act(() => {
    renew();
    context.mocks.clerk().stateChanged();
  });
  release.resolve();
  await waitFor(() => {
    expect(reports).toMatchObject([{ error: { status: 401 } }]);
  });
  expect(credentials).toStrictEqual(["Bearer test-token"]);
  notify();
  await waitFor(() => {
    expect(build()).toHaveAccessibleName("Build in progress");
  });
  expect(credentials).toStrictEqual(["Bearer test-token", "Bearer renewed"]);
});

test.each(["session", "token"])(
  "a read cursor received while Clerk has no %s catches up in the restored workspace",
  async (missing) => {
    const { build, credentials, markRead, renew } = await finishBuild();
    if (missing === "session") {
      act(() => {
        mockClerkSessionTransitioning(true);
      });
    } else {
      mockedClerk.sessionGetToken.mockResolvedValueOnce(null);
    }
    try {
      await markRead();
      renew();
    } finally {
      act(() => {
        if (missing === "session") {
          mockClerkSessionTransitioning(false);
        } else {
          context.mocks.clerk().stateChanged();
        }
      });
    }
    await waitFor(() => {
      expect(build()).toHaveAccessibleName("Build in progress");
    });
    expect(credentials).toStrictEqual(["Bearer renewed"]);
  },
);

test("a workspace switch retires the previous workspace's denied indicator refresh", async () => {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const { credentials, renew } = await finishBuild();
  notify();
  await waitFor(() => {
    expect(reports).toMatchObject([{ error: { status: 401 } }]);
  });
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.organization({
      activeOrg: { id: "org_next", name: "Next workspace" },
      memberships: [{ id: "org_next" }],
    });
    renew();
    clerk.stateChanged();
  });
  await screen.findByLabelText("Next workspace");
  expect(credentials).toStrictEqual(["Bearer test-token"]);
});

test("read-cursor bursts share the indicator refresh throttle and clear unread immediately", async () => {
  const { thread, witness, start } = feeds();
  const leading = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let mode: "initial" | "leading" | "latest" = "initial";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading" && !leading.settled()) {
      leading.resolve();
    } else if (mode === "latest") {
      await release.promise;
      return respond(200, {
        threads: { [witness.id]: "active" },
        unreadAt: {},
      });
    }
    return respond(200, {
      threads: { [thread.id]: "unread" },
      unreadAt: { [thread.id]: thread.updatedAt },
    });
  });

  await start();
  await screen.findByText(thread.title!);
  const link = threadLinkByTitle(thread.title!);
  const witnessLink = threadLinkByTitle(witness.title!);
  await waitFor(() => {
    return expect(link).toHaveAccessibleName("Release review Unread");
  });

  // Start the shared refresh before the burst.
  mode = "leading";
  notify();
  await leading.promise;

  // The read cursor must clear the dot before the server confirms the read.
  mode = "latest";
  const readAt = new Date(Date.parse(thread.updatedAt) + 1000).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: readAt,
  });
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: witness.id,
    lastReadAt: readAt,
  });
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: readAt,
  });
  try {
    await waitFor(() => {
      return expect(link).toHaveAccessibleName("Release review");
    });
    expect(witnessLink).toHaveAccessibleName("Build in progress");
  } finally {
    release.resolve();
  }

  await waitFor(() => {
    return expect(witnessLink).toHaveAccessibleName(
      "Build in progress Running",
    );
  });
  expect(link).toHaveAccessibleName("Release review");
});

test("a newer read cursor during a throttled mark-unread wait is not cleared by the trailing refresh", async () => {
  const { thread, witness, start } = feeds();
  const leading = context.mocks.deferred<void>();
  const newerCursor = context.mocks.deferred<void>();
  const latest = context.mocks.deferred<void>();
  let mode: "initial" | "leading" | "latest" = "initial";
  context.mocks.api(chatThreadsContract.indicators, async ({ respond }) => {
    if (mode === "leading" && !leading.settled()) {
      leading.resolve();
    } else if (mode === "latest") {
      if (!latest.settled()) {
        latest.resolve();
      }
      await newerCursor.promise;
    }
    return respond(200, {
      threads:
        mode === "latest"
          ? { [thread.id]: "unread", [witness.id]: "active" }
          : { [thread.id]: "unread" },
      unreadAt: { [thread.id]: thread.updatedAt },
    });
  });

  await start();
  await screen.findByText(thread.title!);
  const link = threadLinkByTitle(thread.title!);
  const witnessLink = threadLinkByTitle(witness.title!);
  await waitFor(() => {
    return expect(link).toHaveAccessibleName("Release review Unread");
  });

  // Seed an earlier read mark.
  mode = "leading";
  const earlierReadAt = new Date(
    Date.parse(thread.updatedAt) - 1000,
  ).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: earlierReadAt,
  });
  await leading.promise;

  // A newer read cursor supersedes the mark-unread before its response.
  mode = "latest";
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    lastReadAt: null,
  });
  await latest.promise;
  const newerReadAt = new Date(
    Date.parse(thread.updatedAt) + 1000,
  ).toISOString();
  context.mocks.ably.trigger("chatThreadReadCursorUpdated", {
    threadId: thread.id,
    // Hold the older HTTP response until the queued cursor is consumed.
    get lastReadAt() {
      if (!newerCursor.settled()) {
        newerCursor.resolve();
      }
      return newerReadAt;
    },
  });
  await waitFor(() => {
    return expect(witnessLink).toHaveAccessibleName(
      "Build in progress Running",
    );
  });
  expect(link).toHaveAccessibleName("Release review");
});
