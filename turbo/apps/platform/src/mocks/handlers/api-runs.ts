import {
  runsQueueContract,
  runsCancelContract,
} from "@okouai/api-contracts/contracts/run-routes";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { mockApi } from "../msw-contract.ts";

export const apiRunsHandlers = [
  // GET /api/runs/queue
  mockApi(runsQueueContract.getQueue, ({ respond }) =>
    respond(200, {
      concurrency: {
        tier: "limited-free-1",
        limit: 2,
        active: 0,
        available: 2,
        memberUsage: [],
      },
      runningTasks: [],
    }),
  ),

  // POST /api/runs/:id/cancel
  mockApi(runsCancelContract.cancel, ({ params, respond }) =>
    respond(200, {
      id: params.id,
      status: "cancelled",
      message: "Run cancelled",
    }),
  ),

  // POST /api/chat/events
  mockApi(chatEventsContract.send, ({ respond }) =>
    respond(201, {
      threadId: "b0000000-0000-4000-a000-000000000001",
      createdAt: "2026-03-10T00:00:00Z",
    }),
  ),
];
