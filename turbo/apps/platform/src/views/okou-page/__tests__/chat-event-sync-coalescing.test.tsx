import { screen, waitFor } from "@testing-library/react";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { setupPage } from "../../../__tests__/page-helper.ts";
import {
  changeChatThreadList,
  createChatEvent,
} from "../../../mocks/mock-helpers.ts";
import {
  chatEventRowsResponse,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
  type MockChatEventInput,
} from "./chat-event-test-helpers.ts";
import {
  RUN_PATH,
  RUN_THREAD_ID,
  assistantEvent,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const RUN_ID = "d0000000-0000-4000-a000-000000000701";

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
      runId: RUN_ID,
      seqId: 1,
      text: "Initial baseline reply",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(
    screen.findByText("Initial baseline reply"),
  ).resolves.toBeVisible();

  const burstRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000702",
      runId: RUN_ID,
      seqId: 2,
      text: "Burst first message",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000703",
      runId: RUN_ID,
      seqId: 3,
      text: "Burst second message",
    }),
  ]);
  const followUpRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000704",
      runId: RUN_ID,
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
      runId: RUN_ID,
      seqId: 1,
      text: "Starting message",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Starting message")).resolves.toBeVisible();

  const firstBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000712",
      runId: RUN_ID,
      seqId: 2,
      text: "First incremental step",
    }),
  ]);
  const trailingBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000713",
      runId: RUN_ID,
      seqId: 3,
      text: "Second incremental step",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000714",
      runId: RUN_ID,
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
      runId: RUN_ID,
      seqId: 1,
      text: "Cached turn one",
    }),
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000722",
      runId: RUN_ID,
      seqId: 2,
      text: "Cached turn two",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Cached turn two")).resolves.toBeVisible();

  const newRows = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000723",
      runId: RUN_ID,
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
      runId: RUN_ID,
      seqId: 1,
      text: "Order baseline",
    }),
  ];
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: initialEvents,
    activeRunIds: [RUN_ID],
  });
  installEmptyCatchUpMock();

  await setupPage({ context, path: RUN_PATH });
  await expect(screen.findByText("Order baseline")).resolves.toBeVisible();

  const firstBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000732",
      runId: RUN_ID,
      seqId: 2,
      text: "Out-of-order first batch",
    }),
  ]);
  const trailingBatch = rowsForThread([
    assistantEvent({
      id: "00000000-0000-4000-8000-000000000733",
      runId: RUN_ID,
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
