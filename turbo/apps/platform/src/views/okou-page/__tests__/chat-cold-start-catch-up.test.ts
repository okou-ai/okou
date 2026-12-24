import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { click, setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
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
