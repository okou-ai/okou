import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  projectsContract,
  type Project,
  type ProjectEvent,
} from "@okouai/api-contracts/contracts/projects";
import {
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  changeChatThreadList,
  createChatEvent,
} from "../../../mocks/mock-helpers.ts";
import {
  chatEventRowsResponse,
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { queryBootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import { SECOND_ATTACHMENT_THREAD_ID } from "./chat-attachment-test-helpers.ts";
import {
  continuityAttachment,
  continuityEventRow,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  conversationEvents,
  mockChatGeometry,
  requiredElement,
} from "./chat-conversation-locator-test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
  type MockChatEventInput,
} from "./chat-event-test-helpers.ts";
import {
  cachedChatListEvents,
  chatListAuth,
  chatListEvent,
  chatListThread,
  installChatListStream,
} from "./chat-list-test-helpers.ts";
import {
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  promptEvent,
  publishRunUpdate,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle, mockThreadFollowups } from "./chat-test-helpers.ts";
import { threadLinkByTitle } from "./sidebar-test-helpers.tsx";

const context = testContext();

function createUserRows(
  threadId: string,
  entries: readonly { readonly seqId: number; readonly content: string }[],
): ChatEventRow[] {
  return mockChatEventRows(
    normalizeMockChatEvents(
      entries.map((entry) => {
        return {
          id: crypto.randomUUID(),
          role: "user" as const,
          content: entry.content,
          seqId: entry.seqId,
          runId: crypto.randomUUID(),
          createdAt: "2026-10-18T12:00:00Z",
        };
      }),
      threadId,
    ),
  );
}

function requireRow(
  rows: readonly ChatEventRow[],
  index: number,
): ChatEventRow {
  const row = rows[index];
  if (!row) {
    throw new Error(`Missing test row at index ${index}`);
  }
  return row;
}

test("Interrupted catch-up resumes at the last saved message and displays the full transcript once", async () => {
  const thread = continuityThread(943, 1, "Field notes");
  const rows = createUserRows(thread.id, [
    { seqId: 1, content: "Before disconnect" },
    { seqId: 2, content: "While offline" },
    { seqId: 3, content: "Back online" },
  ]);
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 943,
    threads: [thread],
    chatEventRows: rows.slice(0, 1),
  });
  const original = createTestRuntime(context);
  await setupPage({
    ...pageOptions,
    context: original,
    path: `/chats/${thread.id}`,
  });
  await screen.findByText("Before disconnect");
  cleanup();
  original.dispose();

  const sentry = context.mocks.sentry();
  initSentry();
  const interrupted = context.mocks.deferred<unknown>();
  context.mocks.http.post(
    "*" + chatThreadEventsContract.catchUp.path,
    async ({ request }) => {
      interrupted.resolve(await request.json());
      return HttpResponse.error();
    },
  );
  await setupPage({ ...pageOptions, context, path: "/" });
  await screen.findByText("Field notes");
  await waitFor(() => {
    expect(sentry.reports[0]).toMatchObject({
      type: "exception",
      error: { message: "Failed to fetch" },
    });
  });
  await expect(interrupted.promise).resolves.toStrictEqual([[thread.id, 1]]);

  const cursors: number[] = [];
  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    const [[id, since]] = body;
    cursors.push(since);
    const tail = rows.filter((row) => {
      return row.seqId > since;
    });
    return respond(200, { events: { [id]: tail }, notFoundThreads: [] });
  });
  // The next completion must see the cursor committed by the recovery.
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  await waitFor(() => {
    expect(cursors).toStrictEqual([1, 3]);
  });

  // Only the recovered cache can supply the transcript while the direct read waits.
  context.mocks.api(chatThreadEventsContract.rows, ({ never }) => {
    return never();
  });
  click(threadLinkByTitle("Field notes"));
  await expect(screen.findByText("Back online")).resolves.toBeInTheDocument();
  expect(screen.getByText("Before disconnect")).toBeInTheDocument();
  expect(screen.getByText("While offline")).toBeInTheDocument();
});

test.each(["readonly", "readwrite"] as const)(
  "A failed %s transcript transaction stops history warming without rebuilding other chats",
  async (mode) => {
    const updated = continuityThread(944, 1, "Updated notes");
    const missing = continuityThread(944, 2, "Older notes");
    const { pageOptions } = installContinuityWorkspace(context, {
      caseId: 944,
      threads: [updated, missing],
    });
    const sentry = context.mocks.sentry();
    initSentry();
    const failure = new DOMException(
      "Archive unavailable",
      "QuotaExceededError",
    );
    const transaction = IDBDatabase.prototype.transaction;
    vi.spyOn(IDBDatabase.prototype, "transaction").mockImplementation(function (
      this: IDBDatabase,
      stores,
      access,
      options,
    ) {
      if (access === mode && [stores].flat().includes("chat_event_cursors")) {
        throw failure;
      }
      return transaction.call(this, stores, access, options);
    });
    const requests: string[] = [];
    context.mocks.api(chatThreadEventsContract.catchUp, ({ respond }) => {
      requests.push("catch-up");
      return respond(200, {
        events: {
          [updated.id]: createUserRows(updated.id, [
            { seqId: 1, content: "New note" },
          ]),
        },
        notFoundThreads: [missing.id],
      });
    });
    context.mocks.api(chatThreadEventsContract.snapshot, ({ never }) => {
      requests.push("snapshot");
      return never();
    });
    await setupPage({ ...pageOptions, context, path: "/" });
    await screen.findByText("Older notes");
    await waitFor(() => {
      expect(sentry.reports).toContainEqual(
        expect.objectContaining({ type: "exception", error: failure }),
      );
    });
    expect(requests).toStrictEqual(mode === "readonly" ? [] : ["catch-up"]);
  },
);

test("Cold-start catch-up recovers notFoundThreads sequentially and caches each transcript after one tail read", async () => {
  const active = continuityThread(941, 1, "Active dispatch");
  const warmThreads = [
    continuityThread(941, 2, "Warm thread one"),
    continuityThread(941, 3, "Warm thread two"),
    continuityThread(941, 4, "Warm thread three"),
  ] as const;

  const activeOpeningRow = requireRow(
    createUserRows(active.id, [{ seqId: 1, content: "Dispatch opened" }]),
    0,
  );
  const activeSentinelRow = requireRow(
    createUserRows(active.id, [
      { seqId: 2, content: "All recoveries complete" },
    ]),
    0,
  );

  const warmFixtures = warmThreads.map((thread, index) => {
    const label = index + 1;
    const rows = createUserRows(thread.id, [
      { seqId: 1, content: `Snapshot note ${label}` },
      { seqId: 2, content: `Tail note ${label}` },
    ]);
    return {
      thread,
      snapshotRow: requireRow(rows, 0),
      tailRow: requireRow(rows, 1),
      started: context.mocks.deferred<void>(),
      release: context.mocks.deferred<void>(),
    };
  });
  const warmById = new Map(
    warmFixtures.map((fixture) => {
      return [fixture.thread.id, fixture];
    }),
  );
  const [warm1, warm2, warm3] = warmFixtures;
  const activeRecoveryStarted = context.mocks.deferred<void>();
  const activeRecoveryRelease = context.mocks.deferred<void>();

  const ws = installContinuityWorkspace(context, {
    caseId: 941,
    threads: [active, ...warmThreads],
    chatEventRows: [activeOpeningRow],
  });

  let notifyActive = false;
  let inFlightRecoveries = 0;
  let maxInFlightRecoveries = 0;
  const warmRowsSinceSeqIds = new Map<string, number[]>();
  const activeDirectSyncDone = context.mocks.deferred<void>();

  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    const ids = new Set(
      body.map(([threadId]) => {
        return threadId;
      }),
    );
    return respond(200, {
      events: {},
      notFoundThreads: [
        ...warmFixtures
          .filter(({ thread }) => {
            return ids.has(thread.id);
          })
          .map(({ thread }) => {
            return thread.id;
          }),
        ...(ids.has(active.id) ? [active.id] : []),
      ],
    });
  });

  context.mocks.api(
    chatThreadEventsContract.snapshot,
    async ({ params, respond }) => {
      const warm = warmById.get(params.threadId);
      if (warm) {
        inFlightRecoveries += 1;
        maxInFlightRecoveries = Math.max(
          maxInFlightRecoveries,
          inFlightRecoveries,
        );
        warm.started.resolve();
        await warm.release.promise;
        return respond(200, {
          url: `https://snapshot.example/${warm.thread.id}`,
          expiresInSeconds: 60,
          lastEventId: warm.snapshotRow.id,
          lastSeqId: warm.snapshotRow.seqId,
        });
      }
      if (params.threadId === active.id && notifyActive) {
        inFlightRecoveries += 1;
        maxInFlightRecoveries = Math.max(
          maxInFlightRecoveries,
          inFlightRecoveries,
        );
        activeRecoveryStarted.resolve();
        await activeRecoveryRelease.promise;
        return respond(200, {
          url: `https://snapshot.example/${active.id}`,
          expiresInSeconds: 60,
          lastEventId: activeOpeningRow.id,
          lastSeqId: activeOpeningRow.seqId,
        });
      }
      return respond(404, {
        error: {
          code: "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
          message: "No snapshot",
        },
      });
    },
  );

  context.mocks.http.get("https://snapshot.example/:threadId", ({ params }) => {
    const threadId = String(params.threadId);
    const warm = warmById.get(threadId);
    if (warm) {
      return new Response(`${JSON.stringify(warm.snapshotRow)}\n`, {
        status: 200,
      });
    }
    if (threadId === active.id) {
      return new Response(`${JSON.stringify(activeOpeningRow)}\n`, {
        status: 200,
      });
    }
    return new Response("Not found", { status: 404 });
  });

  let activeRecovered = false;
  context.mocks.api(
    chatThreadEventsContract.rows,
    ({ params, query, respond }) => {
      const warm = warmById.get(params.threadId);
      if (warm) {
        const queries = warmRowsSinceSeqIds.get(warm.thread.id) ?? [];
        queries.push(query.sinceSeqId);
        warmRowsSinceSeqIds.set(warm.thread.id, queries);
        inFlightRecoveries -= 1;
        return respond(200, {
          rows: query.sinceSeqId < warm.tailRow.seqId ? [warm.tailRow] : [],
          cursor: {
            lastEventId: warm.tailRow.id,
            lastSeqId: warm.tailRow.seqId,
          },
          hasMore: false,
        });
      }
      if (params.threadId === active.id) {
        if (!notifyActive) {
          return respond(200, {
            rows:
              query.sinceSeqId < activeOpeningRow.seqId
                ? [activeOpeningRow]
                : [],
            cursor: {
              lastEventId: activeOpeningRow.id,
              lastSeqId: activeOpeningRow.seqId,
            },
            hasMore: false,
          });
        }
        if (!activeDirectSyncDone.settled()) {
          activeDirectSyncDone.resolve();
          return respond(200, {
            rows: [],
            cursor: {
              lastEventId: activeOpeningRow.id,
              lastSeqId: activeOpeningRow.seqId,
            },
            hasMore: false,
          });
        }
        if (!activeRecovered) {
          activeRecovered = true;
          inFlightRecoveries -= 1;
          return respond(200, {
            rows: [activeSentinelRow],
            cursor: {
              lastEventId: activeSentinelRow.id,
              lastSeqId: activeSentinelRow.seqId,
            },
            hasMore: false,
          });
        }
        return respond(200, {
          rows: [],
          cursor: {
            lastEventId: activeSentinelRow.id,
            lastSeqId: activeSentinelRow.seqId,
          },
          hasMore: false,
        });
      }
      throw new Error(`Unexpected event-rows request for ${params.threadId}`);
    },
  );

  const original = createTestRuntime(context);
  await setupPage({
    ...ws.pageOptions,
    context: original,
    path: `/chats/${active.id}`,
  });
  await expect(
    screen.findByText("Dispatch opened"),
  ).resolves.toBeInTheDocument();

  await warm1.started.promise;
  notifyActive = true;
  const { auth } = ws.pageOptions;
  context.mocks.ably.triggerOnChannel(
    `user-org:${auth.user.id}:${auth.organization?.activeOrg?.id}`,
    `chatThreadMessageCreated:${active.id}`,
    { threadId: active.id },
  );

  await activeDirectSyncDone.promise;
  expect(maxInFlightRecoveries).toBe(1);
  expect(warm2.started.settled()).toBeFalsy();
  expect(warm3.started.settled()).toBeFalsy();
  expect(activeRecoveryStarted.settled()).toBeFalsy();

  warm1.release.resolve();
  await warm2.started.promise;
  expect(maxInFlightRecoveries).toBe(1);
  expect(warm3.started.settled()).toBeFalsy();
  expect(activeRecoveryStarted.settled()).toBeFalsy();

  warm2.release.resolve();
  await warm3.started.promise;
  expect(maxInFlightRecoveries).toBe(1);
  expect(activeRecoveryStarted.settled()).toBeFalsy();

  warm3.release.resolve();
  await activeRecoveryStarted.promise;
  expect(maxInFlightRecoveries).toBe(1);

  activeRecoveryRelease.resolve();

  await expect(
    screen.findByText("All recoveries complete"),
  ).resolves.toBeInTheDocument();

  expect(maxInFlightRecoveries).toBe(1);
  for (const warm of warmFixtures) {
    expect(warmRowsSinceSeqIds.get(warm.thread.id)).toStrictEqual([1]);
  }

  cleanup();
  original.dispose();

  const holdRemote = context.mocks.deferred<void>();
  const remoteRequested = context.mocks.deferred<void>();
  context.mocks.api(chatThreadEventsContract.rows, async ({ respond }) => {
    if (!remoteRequested.settled()) {
      remoteRequested.resolve();
    }
    await holdRemote.promise;
    return respond(200, {
      rows: [],
      cursor: {
        lastEventId: warm3.tailRow.id,
        lastSeqId: warm3.tailRow.seqId,
      },
      hasMore: false,
    });
  });

  const reopened = await startPage({
    ...ws.pageOptions,
    context: createTestRuntime(context),
    path: `/chats/${warm3.thread.id}`,
  });
  await remoteRequested.promise;
  await expect(
    screen.findByText("Snapshot note 3"),
  ).resolves.toBeInTheDocument();
  await expect(screen.findByText("Tail note 3")).resolves.toBeInTheDocument();

  holdRemote.resolve();
  await reopened.ready;
});

test("Cold-start transcript load paginates while hasMore is true and stops once hasMore is false", async () => {
  const thread = continuityThread(942, 1, "Paginated cold start");
  const rows = createUserRows(thread.id, [
    { seqId: 1, content: "Archived opening note" },
    { seqId: 2, content: "First tail page note" },
    { seqId: 3, content: "Final tail page note" },
  ]);
  const snapshotRow = requireRow(rows, 0);
  const firstTailRow = requireRow(rows, 1);
  const finalTailRow = requireRow(rows, 2);

  const ws = installContinuityWorkspace(context, {
    caseId: 942,
    threads: [thread],
    chatEventRows: [],
  });

  context.mocks.api(chatThreadEventsContract.snapshot, ({ respond }) => {
    return respond(200, {
      url: `https://snapshot.example/${thread.id}`,
      expiresInSeconds: 60,
      lastEventId: snapshotRow.id,
      lastSeqId: snapshotRow.seqId,
    });
  });

  context.mocks.http.get(`https://snapshot.example/${thread.id}`, () => {
    return new Response(`${JSON.stringify(snapshotRow)}\n`, { status: 200 });
  });

  const requestedSinceSeqIds: number[] = [];
  context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
    requestedSinceSeqIds.push(query.sinceSeqId);
    if (query.sinceSeqId === 1) {
      return respond(200, {
        rows: [firstTailRow],
        cursor: { lastEventId: firstTailRow.id, lastSeqId: firstTailRow.seqId },
        hasMore: true,
      });
    }
    if (query.sinceSeqId === 2) {
      return respond(200, {
        rows: [finalTailRow],
        cursor: { lastEventId: finalTailRow.id, lastSeqId: finalTailRow.seqId },
        hasMore: false,
      });
    }
    return respond(200, {
      rows: [],
      cursor: { lastEventId: finalTailRow.id, lastSeqId: finalTailRow.seqId },
      hasMore: false,
    });
  });

  await setupPage({
    ...ws.pageOptions,
    context,
    path: `/chats/${thread.id}`,
  });

  await expect(
    screen.findByText("Archived opening note"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("First tail page note"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Final tail page note"),
  ).resolves.toBeInTheDocument();
  expect(requestedSinceSeqIds).toStrictEqual([1, 2]);
});

test("chat-continuity-history-003 scrolling to the end then using Control Up restores the top of six turns", async () => {
  mockChatGeometry();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: conversationEvents(6),
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Locator answer 6");
  const viewport = requiredElement(
    "[data-scroll-container]",
    requiredElement("[data-chat-thread-container-id]"),
  );
  await waitFor(() => {
    return expect(
      viewport.scrollTop + viewport.clientHeight,
    ).toBeGreaterThanOrEqual(viewport.scrollHeight);
  });
  fireEvent.wheel(viewport, { deltaY: -300 });
  viewport.scrollTop = 35;
  fireEvent.scroll(viewport);
  fireEvent.wheel(viewport, { deltaY: -34 });
  viewport.scrollTop = 1;
  fireEvent.scroll(viewport);
  click(await findFastControl("button", "Scroll to bottom"));
  await waitFor(() => {
    expect(viewport.scrollTop + viewport.clientHeight).toBeGreaterThanOrEqual(
      viewport.scrollHeight,
    );
    expect(queryFastControl("button", "Scroll to bottom")).toBeNull();
  });
  expect(screen.getByText("Locator answer 6")).toBeInTheDocument();
  viewport.focus();
  await userEvent.keyboard("{Control>}{ArrowUp}{/Control}");
  await waitFor(() => {
    return expect(viewport.scrollTop).toBe(0);
  });
  await expect(
    findFastControl("button", "Scroll to bottom"),
  ).resolves.toBeInTheDocument();
});

test("chat-continuity-history-001 opening a long history keeps its final repeated request anchored once", async () => {
  mockChatGeometry();
  const file = continuityAttachment(769, 1, "request.pdf", "application/pdf");
  const rows = conversationEvents(24);
  const events = rows.map((e, i) => {
    return e.role === "user" && i >= 22 && i < 44
      ? {
          ...e,
          content: "Prepare the same report",
          ...(i === 26
            ? {
                fileParts: [
                  {
                    type: "file" as const,
                    fileId: file.id,
                    filenameSnapshot: file.filename,
                    contentType: file.contentType,
                  },
                ],
              }
            : {}),
        }
      : e;
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, chatEvents: events });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Locator answer 24");
  const final = await screen.findByText("Locator answer 22");
  expect(screen.queryByText("Locator answer 11")).toBeNull();
  await expect(findComposer()).resolves.toBeEnabled();
  const anchor = final.closest<HTMLElement>(
    "[data-chat-scroll-anchor-event-id]",
  );
  expect(anchor).toBeInTheDocument();
  expect(
    document.querySelectorAll(
      '[data-chat-scroll-anchor-event-id="' +
        anchor!.dataset.chatScrollAnchorEventId +
        '"]',
    ),
  ).toHaveLength(1);
});

test("chat-continuity-history-006 acknowledging a steer replaces the main pending turn without writing the side pane", async () => {
  const side = SECOND_ATTACHMENT_THREAD_ID,
    gate = context.mocks.deferred<void>(),
    queued = context.mocks.deferred<string>();
  const text = "Steer this active run once";
  const runId = "a9000000-0000-4000-a000-000000000761";
  const lifecycle = mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    threadTitle: "Main plan",
    activeRunIds: [runId],
    chatEvents: [
      {
        id: "1ed06126-f705-43b6-8347-2807ee800101",
        role: "user",
        content: "Previous task",
        runId,
        createdAt: "2026-08-01T10:00:00Z",
      },
    ],
    appendGate: gate.promise,
    onQueuedEventAppend: (body) => {
      return queued.resolve(body.clientEventId);
    },
  });
  const mainRows = mockChatEventRows(
    normalizeMockChatEvents(
      [
        {
          id: "1ed06126-f705-43b6-8347-2807ee800101",
          role: "user",
          content: "Previous task",
          runId,
          createdAt: "2026-08-01T10:00:00Z",
        },
      ],
      RUN_THREAD_ID,
    ),
  );
  const sideRows = mockChatEventRows(
    normalizeMockChatEvents(
      [
        {
          id: "1ed06126-f705-43b6-8347-2807ee800102",
          role: "assistant",
          content: "Side answer",
          createdAt: "2026-08-01T10:01:00Z",
        },
      ],
      side,
    ),
  );
  const mainThread = {
    ...continuityThread(788, 1, "Main plan"),
    id: RUN_THREAD_ID,
  };
  const sideThread = { ...continuityThread(788, 2, "Side plan"), id: side };
  const view = installContinuityWorkspace(context, {
    caseId: 788,
    threads: [mainThread, sideThread],
    chatEventRows: [...mainRows, ...sideRows],
  });
  await setupPage({
    context,
    path: RUN_PATH + "?pnl_type=chat&pnl_threadId=" + side,
    ...view.pageOptions,
  });
  const other = (await screen.findByText("Side answer")).closest<HTMLElement>(
    "[data-chat-thread-container-id]",
  )!;
  const main = (await screen.findByText("Previous task")).closest<HTMLElement>(
    "[data-chat-thread-container-id]",
  )!;
  expect(main).toHaveAttribute("data-chat-thread-container-id", RUN_THREAD_ID);
  expect(other).toHaveAttribute("data-chat-thread-container-id", side);
  await findFastControl("button", /stop|interrupt/i, main);
  await fill(within(main).getByRole("textbox", { name: "Message" }), text);
  click(await findFastControl("button", "Send", main));
  const turn = await queued.promise;
  const pending = main.querySelectorAll("[data-role=user]");
  expect(
    Array.from(pending).filter((row) => {
      return row.textContent?.includes(text);
    }),
  ).toHaveLength(1);
  expect(within(other).queryByText(text)).toBeNull();
  gate.resolve();
  mainRows.push(
    ...mockChatEventRows(
      normalizeMockChatEvents(
        [
          {
            id: turn,
            seqId: 2,
            role: "user",
            content: text,
            runId,
            createdAt: "2026-08-01T10:02:00Z",
          },
          {
            id: "1ed06126-f705-43b6-8347-2807ee800104",
            seqId: 3,
            role: "assistant",
            content: "Acknowledged main steer",
            runId,
            createdAt: "2026-08-01T10:03:00Z",
          },
        ],
        RUN_THREAD_ID,
      ),
    ),
  );
  view.setChatEventRows([...mainRows, ...sideRows]);
  lifecycle.completeRun("Acknowledged main steer");
  await within(main).findByText("Acknowledged main steer");
  await waitFor(() => {
    expect(within(main).getAllByText(text)).toHaveLength(1);
    const match = main.querySelectorAll(
      '[data-chat-scroll-anchor-event-id="' + turn + '"]',
    );
    expect(match).toHaveLength(1);
    expect(match[0]).toHaveTextContent(text);
  });
  expect(within(other).queryByText(text)).toBeNull();
  expect(within(other).getByText("Side answer")).toBeInTheDocument();
});

test("Both panes keep their own prompts and replies when their histories advance to the same sequence", async () => {
  const main = continuityThread(798, 1, "Launch");
  const side = continuityThread(798, 2, "Budget");
  function turn(threadId: string, question: string, answer: string) {
    const runId = crypto.randomUUID();
    return {
      prompt: continuityEventRow(798, 1, threadId, "input.prompt", {
        runId,
        payload: {
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: question }],
          },
        },
      }),
      reply: continuityEventRow(798, 2, threadId, "output.message", {
        runId,
        payload: { content: answer },
      }),
    };
  }
  const launch = turn(main.id, "When is launch?", "Next Tuesday");
  const budget = turn(side.id, "Who approves?", "Finance");
  const prompts = [launch.prompt, budget.prompt];
  const view = installContinuityWorkspace(context, {
    caseId: 798,
    threads: [main, side],
    chatEventRows: prompts,
  });
  await setupPage({
    context,
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
    ...view.pageOptions,
  });
  await screen.findByText("When is launch?");
  await screen.findByText("Who approves?");
  const left = within(
    requiredElement(`[data-chat-thread-container-id="${main.id}"]`),
  );
  const right = within(
    requiredElement(`[data-chat-thread-container-id="${side.id}"]`),
  );
  view.setChatEventRows([...prompts, budget.reply]);
  publishRunUpdate(side.id);
  await right.findByText("Finance");
  view.setChatEventRows([...prompts, budget.reply, launch.reply]);
  publishRunUpdate(main.id);
  await left.findByText("Next Tuesday");
  expect(left.getByText("When is launch?")).toBeInTheDocument();
  expect(left.queryByText("Finance")).toBeNull();
  expect(right.getByText("Who approves?")).toBeInTheDocument();
  expect(right.getByText("Finance")).toBeInTheDocument();
  expect(right.queryByText("Next Tuesday")).toBeNull();
});

test("chat-continuity-history-007 a thread opened in the side pane shows its own follow-up", async () => {
  const side = SECOND_ATTACHMENT_THREAD_ID;
  const mainInput = "1ed06126-f705-43b6-8347-2807ee800171";
  const sideInput = "1ed06126-f705-43b6-8347-2807ee800172";
  function completedTurn(
    threadId: string,
    ids: { input: string; answer: string; done: string; run: string },
    answer: string,
  ) {
    return mockChatEventRows(
      normalizeMockChatEvents(
        [
          promptEvent({
            id: ids.input,
            runId: ids.run,
            seqId: 1,
            text: "Draft a plan",
          }),
          assistantEvent({
            id: ids.answer,
            runId: ids.run,
            seqId: 2,
            text: answer,
          }),
          completedEvent({ id: ids.done, runId: ids.run, seqId: 3 }),
        ],
        threadId,
      ),
    );
  }
  const view = installContinuityWorkspace(context, {
    caseId: 797,
    threads: [
      { ...continuityThread(797, 1, "Main plan"), id: RUN_THREAD_ID },
      { ...continuityThread(797, 2, "Side plan"), id: side },
    ],
    chatEventRows: [
      ...completedTurn(
        RUN_THREAD_ID,
        {
          input: mainInput,
          answer: "1ed06126-f705-43b6-8347-2807ee800173",
          done: "1ed06126-f705-43b6-8347-2807ee800174",
          run: "a9000000-0000-4000-a000-000000000771",
        },
        "Main answer",
      ),
      ...completedTurn(
        side,
        {
          input: sideInput,
          answer: "1ed06126-f705-43b6-8347-2807ee800175",
          done: "1ed06126-f705-43b6-8347-2807ee800176",
          run: "a9000000-0000-4000-a000-000000000772",
        },
        "Side answer",
      ),
    ],
  });
  mockThreadFollowups(context, {
    [mainInput]: { kind: "talk", prompt: "Expand the main plan" },
    [sideInput]: { kind: "talk", prompt: "Expand the side plan" },
  });
  await setupPage({
    context,
    path: RUN_PATH + "?pnl_type=chat&pnl_threadId=" + side,
    ...view.pageOptions,
  });
  const sidePane = (
    await screen.findByText("Side answer")
  ).closest<HTMLElement>("[data-chat-thread-container-id]")!;
  const mainPane = (
    await screen.findByText("Main answer")
  ).closest<HTMLElement>("[data-chat-thread-container-id]")!;
  expect(sidePane).toHaveAttribute("data-chat-thread-container-id", side);
  await expect(
    within(sidePane).findByText("Expand the side plan"),
  ).resolves.toBeVisible();
  await expect(
    within(mainPane).findByText("Expand the main plan"),
  ).resolves.toBeVisible();
});

const COALESCING_RUN_ID = "d0000000-0000-4000-a000-000000000701";

function rowsForThread(events: readonly MockChatEventInput[]) {
  return mockChatEventRows(normalizeMockChatEvents(events, RUN_THREAD_ID));
}

function installEmptyCatchUpMock(): void {
  context.mocks.api(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    const events: Record<string, never[]> = {};
    for (const [threadId] of body) {
      events[threadId] = [];
    }
    return respond(200, { events, notFoundThreads: [] });
  });
}

/**
 * Drain the shared credential Ably payload loop by enqueueing `threadListChanged`
 * behind preceding `chatThreadMessageCreated` messages and awaiting its HTTP hit.
 */
async function flushChatDatabaseRealtimeQueue(): Promise<void> {
  const drained = context.mocks.deferred<void>();
  context.mocks.http.get("*/api/projects/events", () => {
    if (!drained.settled()) {
      drained.resolve();
    }
    return HttpResponse.json({
      events: [],
      cursor: { lastEventId: null, lastSeqId: 0 },
      hasMore: false,
    });
  });
  changeChatThreadList();
  await drained.promise;
}

test("chat-event-sync-001 coalesces concurrent notifications and skips trailing fetch when the watermark is already covered", async () => {
  const initialEvents = [
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000701",
      runId: COALESCING_RUN_ID,
      seqId: 1,
      text: "Initial baseline reply",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [COALESCING_RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(
    screen.findByText("Initial baseline reply"),
  ).resolves.toBeVisible();

  const burstRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000702",
      runId: COALESCING_RUN_ID,
      seqId: 2,
      text: "Burst first message",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000703",
      runId: COALESCING_RUN_ID,
      seqId: 3,
      text: "Burst second message",
    }),
  ]);
  const followUpRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000704",
      runId: COALESCING_RUN_ID,
      seqId: 4,
      text: "Post-watermark reply",
    }),
  ]);

  const firstFetchStarted = context.mocks.deferred<void>();
  const releaseFirstFetch = context.mocks.deferred<void>();
  const sinceSeqIds: number[] = [];

  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ query, respond }) => {
      const sinceSeqId = query.sinceSeqId ?? 0;
      sinceSeqIds.push(sinceSeqId);
      if (sinceSeqId === 1) {
        if (!firstFetchStarted.settled()) {
          firstFetchStarted.resolve();
        }
        await releaseFirstFetch.promise;
        return respond(200, chatEventRowsResponse(burstRows, query));
      }
      if (sinceSeqId === 3) {
        return respond(200, chatEventRowsResponse(followUpRows, query));
      }
      return respond(200, chatEventRowsResponse([], query));
    },
  );

  // First notification starts an in-flight GET /event-rows?sinceSeqId=1.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  await firstFetchStarted.promise;

  // Overlapping notifications arrive while the first request is in flight.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 3 });
  await flushChatDatabaseRealtimeQueue();

  // Single-flight prevents any concurrent duplicate request.
  expect(sinceSeqIds).toStrictEqual([1]);

  // Release the first request, which returns both seq 2 and seq 3.
  releaseFirstFetch.resolve();
  await expect(
    screen.findByText("Burst second message"),
  ).resolves.toBeVisible();

  // A delayed notification whose watermark is already cached must skip HTTP,
  // while a higher watermark still triggers a single incremental fetch.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 3 });
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 4 });
  await expect(
    screen.findByText("Post-watermark reply"),
  ).resolves.toBeVisible();

  expect(sinceSeqIds).toStrictEqual([1, 3]);
});

test("chat-event-sync-002 coalesces multiple in-flight notifications into one trailing fetch using the updated cursor", async () => {
  const initialEvents = [
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000711",
      runId: COALESCING_RUN_ID,
      seqId: 1,
      text: "Starting message",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [COALESCING_RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Starting message")).resolves.toBeVisible();

  const firstBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000712",
      runId: COALESCING_RUN_ID,
      seqId: 2,
      text: "First incremental step",
    }),
  ]);
  const trailingBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000713",
      runId: COALESCING_RUN_ID,
      seqId: 3,
      text: "Second incremental step",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000714",
      runId: COALESCING_RUN_ID,
      seqId: 4,
      text: "Final coalesced step",
    }),
  ]);

  const firstFetchStarted = context.mocks.deferred<void>();
  const releaseFirstFetch = context.mocks.deferred<void>();
  const sinceSeqIds: number[] = [];

  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ query, respond }) => {
      const sinceSeqId = query.sinceSeqId ?? 0;
      sinceSeqIds.push(sinceSeqId);
      if (sinceSeqId === 1) {
        if (!firstFetchStarted.settled()) {
          firstFetchStarted.resolve();
        }
        await releaseFirstFetch.promise;
        return respond(200, chatEventRowsResponse(firstBatch, query));
      }
      if (sinceSeqId === 2) {
        return respond(200, chatEventRowsResponse(trailingBatch, query));
      }
      return respond(200, chatEventRowsResponse([], query));
    },
  );

  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  await firstFetchStarted.promise;

  // Multiple notifications arrive while the first fetch is in flight, including
  // higher watermarks and a payload-less notification.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 3 });
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 4 });
  createChatEvent(RUN_THREAD_ID);
  await flushChatDatabaseRealtimeQueue();

  expect(sinceSeqIds).toStrictEqual([1]);

  releaseFirstFetch.resolve();
  await expect(
    screen.findByText("Final coalesced step"),
  ).resolves.toBeVisible();

  // Only one trailing fetch ran after the first completed, using the new cursor.
  expect(sinceSeqIds).toStrictEqual([1, 2]);
});

test("chat-event-sync-003 skips HTTP when delayed watermark is already cached in IndexedDB", async () => {
  const initialEvents = [
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000721",
      runId: COALESCING_RUN_ID,
      seqId: 1,
      text: "Cached turn one",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000722",
      runId: COALESCING_RUN_ID,
      seqId: 2,
      text: "Cached turn two",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [COALESCING_RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Cached turn two")).resolves.toBeVisible();

  const newRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000723",
      runId: COALESCING_RUN_ID,
      seqId: 3,
      text: "Uncached turn three",
    }),
  ]);
  const sinceSeqIds: number[] = [];

  context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
    const sinceSeqId = query.sinceSeqId ?? 0;
    sinceSeqIds.push(sinceSeqId);
    if (sinceSeqId === 2) {
      return respond(200, chatEventRowsResponse(newRows, query));
    }
    return respond(200, chatEventRowsResponse([], query));
  });

  // Already-cached watermarks should not issue HTTP requests.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 1 });
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  // Follow with a newer watermark so we wait deterministically for the loop.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 3 });

  await expect(screen.findByText("Uncached turn three")).resolves.toBeVisible();
  await waitFor(() => {
    expect(sinceSeqIds).toStrictEqual([2]);
  });
});

test("chat-event-sync-004 preserves the highest pending watermark when in-flight notifications arrive out of order", async () => {
  const initialEvents = [
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000731",
      runId: COALESCING_RUN_ID,
      seqId: 1,
      text: "Order baseline",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [COALESCING_RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Order baseline")).resolves.toBeVisible();

  const firstBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000732",
      runId: COALESCING_RUN_ID,
      seqId: 2,
      text: "Out-of-order first batch",
    }),
  ]);
  const trailingBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000733",
      runId: COALESCING_RUN_ID,
      seqId: 3,
      text: "Out-of-order high watermark",
    }),
  ]);

  const firstFetchStarted = context.mocks.deferred<void>();
  const releaseFirstFetch = context.mocks.deferred<void>();
  const sinceSeqIds: number[] = [];

  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ query, respond }) => {
      const sinceSeqId = query.sinceSeqId ?? 0;
      sinceSeqIds.push(sinceSeqId);
      if (sinceSeqId === 1) {
        if (!firstFetchStarted.settled()) {
          firstFetchStarted.resolve();
        }
        await releaseFirstFetch.promise;
        return respond(200, chatEventRowsResponse(firstBatch, query));
      }
      if (sinceSeqId === 2) {
        return respond(200, chatEventRowsResponse(trailingBatch, query));
      }
      return respond(200, chatEventRowsResponse([], query));
    },
  );

  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  await firstFetchStarted.promise;

  // Higher watermark arrives before a lower out-of-order watermark while round 1 is in flight.
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 3 });
  createChatEvent(RUN_THREAD_ID, { syncThroughSeqId: 2 });
  await flushChatDatabaseRealtimeQueue();

  expect(sinceSeqIds).toStrictEqual([1]);

  releaseFirstFetch.resolve();
  await expect(
    screen.findByText("Out-of-order high watermark"),
  ).resolves.toBeVisible();
  expect(sinceSeqIds).toStrictEqual([1, 2]);
});

test("chat-offline-cache-003 confirmed absence replaces the remembered chat and dismisses loading", async () => {
  const thread = continuityThread(768, 1, "Remembered workspace chat");
  const gate = context.mocks.deferred<void>();
  const w = installContinuityWorkspace(context, {
    caseId: 768,
    threads: [thread],
  });
  installChatListStream(context, {
    caseId: 768,
    snapshot: [],
    events: [chatListEvent(768, 2, "deleted", thread.id)],
    remoteGate: gate.promise,
  });
  const started = await startPage({
    context,
    path: "/chats/" + thread.id,
    ...w.pageOptions,
  });
  await screen.findByText("Remembered workspace chat", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(findComposer()).resolves.toBeEnabled();
  gate.resolve();
  await started.ready;
  await screen.findByText("Chat thread not found");
  expect(screen.queryByRole("textbox", { name: "Message" })).toBeNull();
  expect(queryBootstrapSkeleton()).toHaveAttribute("aria-hidden", "true");
});

test("worker-runtime-002 Reopening a conversation reads only rows belonging to the member's selected workspace", async () => {
  const user = { id: "local-archive-owner", fullName: "Archive reader" };
  const member = (id: string) => {
    return {
      user,
      organization: { activeOrg: { id, name: id }, memberships: [{ id }] },
    };
  };
  const sources = [
    {
      org: "archive-east",
      id: "0ef0613e-49f0-4532-8e75-7b0e585b5391",
      text: "East accounting report",
    },
    {
      org: "archive-west",
      id: "d26ef4c4-65ca-4d63-8e52-7b4734ab55ec",
      text: "West planning report",
    },
  ];

  for (const entry of sources) {
    const open = createTestRuntime(context);
    mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      chatEvents: [
        assistantEvent({
          id: entry.id,
          runId: "fa01e1ce-4214-4ffe-9b79-409b7d220215",
          seqId: 1,
          text: entry.text,
        }),
      ],
    });
    await setupPage({
      context: open,
      path: RUN_PATH,
      auth: member(entry.org),
    });
    await expect(screen.findByText(entry.text)).resolves.toBeVisible();
    cleanup();
    if (vi.isMockFunction(history.replaceState)) {
      vi.mocked(history.replaceState).mockRestore();
    }
  }
  for (const entry of sources) {
    const online = context.mocks.deferred<void>();
    context.mocks.http.get("*/api/chat-threads/:id/event-rows", async () => {
      await online.promise;
      return Response.json({
        rows: [],
        cursor: { lastEventId: null, lastSeqId: 0 },
        hasMore: false,
      });
    });
    const open = createTestRuntime(context);
    const page = await startPage({
      context: open,
      path: RUN_PATH,
      auth: member(entry.org),
    });
    await page.content;
    await expect(screen.findByText(entry.text)).resolves.toBeVisible();
    for (const other of sources.filter((source) => {
      return source !== entry;
    })) {
      expect(screen.queryByText(other.text)).toBeNull();
    }
    online.resolve();
    await page.ready;
    cleanup();
    if (vi.isMockFunction(history.replaceState)) {
      vi.mocked(history.replaceState).mockRestore();
    }
  }
});

const recoveryOldTitle = "Earlier title";
const recoveryUpdatedTitle = "Updated after reconnect";
const recoveryReply = "Reply received after reconnect";

async function openRecoveryConversation() {
  const member = chatListAuth(854),
    chat = chatListThread(31, recoveryOldTitle);
  const replies: MockChatEventInput[] = [
    {
      role: "assistant",
      content: "Original reply",
      seqId: 1,
      createdAt: "2026-08-01T09:00:00Z",
      runId: "d0000000-0000-4000-a000-000000000103",
      runEventId: "start",
      sequenceNumber: 1,
    },
  ];
  mockChatLifecycle(context, {
    threadId: chat.id,
    threadTitle: recoveryOldTitle,
    chatEvents: replies,
  });
  const list = installChatListStream(context, {
    caseId: 854,
    snapshot: [chat],
  });
  await setupPage({
    context,
    path: "/chats/" + chat.id,
    auth: member,
    cachedChatThreadEvents: cachedChatListEvents(854, [chat]),
  });
  await screen.findByText("Original reply");
  await findFastControl("link", new RegExp(recoveryOldTitle));
  return {
    threadId: chat.id,
    rename() {
      list.setEvents([
        chatListEvent(854, 2, "renamed", chat.id, {
          title: recoveryUpdatedTitle,
        }),
      ]);
    },
    replies,
  };
}

async function expectRecoveryRenamed() {
  await findFastControl("link", new RegExp(recoveryUpdatedTitle));
  expect(queryFastControl("link", new RegExp(recoveryOldTitle))).toBeNull();
}

test("chat-sync-recovery-001 a hidden browser tab applies the ordinary title update before the member returns", async () => {
  const page = await openRecoveryConversation(),
    visibility = context.mocks.browser.visibilityState("visible");
  visibility.changeTo("hidden");
  page.rename();
  changeChatThreadList();
  await expectRecoveryRenamed();
  visibility.changeTo("visible");
  await expectRecoveryRenamed();
  expect(document.visibilityState).toBe("visible");
});

test("chat-sync-recovery-003 new notifications after reconnect update the chat title and replies", async () => {
  const page = await openRecoveryConversation();
  context.mocks.ably.triggerConnectionState("suspended");
  page.rename();
  page.replies.push({
    role: "assistant",
    content: recoveryReply,
    seqId: 3,
    runId: "d0000000-0000-4000-a000-000000000104",
    runEventId: "missed",
    sequenceNumber: 1,
    createdAt: "2026-08-01T09:10:00Z",
  });
  context.mocks.ably.triggerConnectionState("connected");
  changeChatThreadList();
  createChatEvent(page.threadId);
  await expectRecoveryRenamed();
  await expect(screen.findByText(recoveryReply)).resolves.toBeInTheDocument();
});

test("chat-sync-recovery-006 a new notification after credential reconnect updates Projects on the home route", async () => {
  const now = "2026-08-02T09:00:00Z";
  const project = (name: string, sortOrder: string): Project => {
    return {
      name,
      sortOrder,
      id: crypto.randomUUID(),
      createdAt: now,
      updatedAt: now,
    };
  };
  const first = project("Earlier Project", "a0"),
    retired = project("Retired Project", "a1"),
    created = project("New Project", "a2");
  let events: ProjectEvent[] = [];
  const seed = crypto.randomUUID();
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [first, retired],
      latestEventId: seed,
      latestSeqId: 1,
    });
  });
  context.mocks.api(projectsContract.events, ({ query, respond }) => {
    return respond(200, {
      events: events.filter((e) => {
        return e.seqId > (query.sinceSeqId ?? 0);
      }),
      hasMore: false,
    });
  });
  await setupPage({
    context,
    path: "/",
    auth: chatListAuth(855),
  });
  const row = (name: string) => {
    return "Show or hide chats in " + name;
  };
  await findFastControl("button", row(first.name));
  await findFastControl("button", row(retired.name));
  context.mocks.ably.triggerConnectionState("suspended", {
    code: 40_142,
    statusCode: 401,
    message: "Credential expired",
  });
  events = [
    {
      projectId: first.id,
      kind: "renamed",
      name: "Renamed Project",
      sortOrder: "a0",
    },
    { projectId: retired.id, kind: "deleted", name: null, sortOrder: null },
    {
      projectId: created.id,
      kind: "created",
      name: created.name,
      sortOrder: created.sortOrder,
    },
  ].map((event, index) => {
    return {
      ...event,
      seqId: index + 2,
      id: crypto.randomUUID(),
      createdAt: now,
    };
  }) as ProjectEvent[];
  context.mocks.ably.triggerConnectionState("connected");
  changeChatThreadList();
  await findFastControl("button", row("Renamed Project"));
  await findFastControl("button", row(created.name));
  await waitFor(() => {
    expect(queryFastControl("button", row(first.name))).toBeNull();
    expect(queryFastControl("button", row(retired.name))).toBeNull();
  });
  expect(location.pathname).toBe("/");
});

test("chat-sync-recovery-007 new replies still arrive when a member cancels navigation", async () => {
  const page = await openRecoveryConversation();
  window.dispatchEvent(new Event("beforeunload", { cancelable: true }));

  page.replies.push({
    role: "assistant",
    content: "Reply after staying on the page",
    seqId: 2,
    createdAt: "2026-08-01T09:01:00Z",
  });
  createChatEvent(page.threadId);
  await expect(
    screen.findByText("Reply after staying on the page"),
  ).resolves.toBeInTheDocument();
});

test("message-port-019 Split conversations receive the right rows when the second response finishes first", async () => {
  const chapters = ["Electrical upgrades", "Roof repair"].map(
    (title, index) => {
      const thread = continuityThread(804, index + 1, title);
      const text = "Instructions for " + title;
      const [row] = mockChatEventRows(
        normalizeMockChatEvents(
          [
            promptEvent({
              id: crypto.randomUUID(),
              runId: crypto.randomUUID(),
              seqId: 1,
              text,
            }),
          ],
          thread.id,
        ),
      );
      if (!row) {
        throw new Error("Missing transcript fixture");
      }
      return {
        thread,
        text,
        row,
        requested: context.mocks.deferred<void>(),
        released: context.mocks.deferred<void>(),
      };
    },
  );
  const [primary, side] = chapters;
  if (!primary || !side) {
    throw new Error("Two transcripts are required");
  }
  const workspace = installContinuityWorkspace(context, {
    caseId: 804,
    threads: [primary.thread, side.thread],
    chatEventRows: [],
  });
  context.mocks.api(
    chatThreadEventsContract.rows,
    async ({ params, query, respond }) => {
      const match = chapters.find((c) => {
        return c.thread.id === params.threadId;
      });
      if (!match) {
        throw new Error("Unexpected thread");
      }
      if (query.sinceEventId) {
        return respond(200, {
          rows: [],
          cursor: {
            lastEventId: query.sinceEventId,
            lastSeqId: query.sinceSeqId,
          },
          hasMore: false,
        });
      }
      match.requested.resolve();
      await match.released.promise;
      return respond(200, {
        rows: [match.row],
        cursor: { lastEventId: match.row.id, lastSeqId: 1 },
        hasMore: false,
      });
    },
  );
  const page = await startPage({
    context,
    ...workspace.pageOptions,
    path:
      "/chats/" +
      primary.thread.id +
      "?pnl_type=chat&pnl_threadId=" +
      side.thread.id,
  });
  await Promise.all(
    chapters.map((c) => {
      return c.requested.promise;
    }),
  );
  side.released.resolve();
  await expect(screen.findByText(side.text)).resolves.toBeVisible();
  expect(screen.queryByText(primary.text)).toBeNull();
  primary.released.resolve();
  await page.ready;
  for (const chat of chapters) {
    const transcript = await screen.findByText(chat.text);
    expect(
      transcript.closest("[data-chat-thread-container-id]"),
    ).toHaveAttribute("data-chat-thread-container-id", chat.thread.id);
  }
});
