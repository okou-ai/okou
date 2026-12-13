import { randomUUID } from "node:crypto";

import { chatEventRowSchema } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  cronProjectChatEventSearchContract,
  cronSnapshotChatEventsContract,
} from "@okouai/api-contracts/contracts/cron";
import { describe, expect, it, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { cronProjectChatEventSearchRoutes } from "../cron-project-chat-event-search";
import { cronSnapshotChatEventsRoutes } from "../cron-snapshot-chat-events";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function events(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return setupApp({ context, routes: chatThreadRoutes })(
    chatThreadEventsContract,
  );
}

async function sendAuto(
  actor: ApiTestUser,
  body: Parameters<typeof chat.requestSendEvent>[1],
): Promise<string> {
  const sent = await chat.requestSendEvent(actor, body, [201]);
  if (sent.status !== 201) {
    throw new Error("Expected the prompt to be accepted");
  }
  return sent.body.threadId;
}

/**
 * An owner's thread with two accepted Auto prompts, the first carrying a
 * feedback part; the same user also belongs to another workspace. Background
 * work of both sends has settled so every read sees the same rows.
 */
async function threadWithFeedbackPrompts() {
  const owner = bdd.user();
  const elsewhere = bdd.user({ userId: owner.userId });
  const feedback = {
    type: "feedback" as const,
    quote: "Earlier",
    note: [{ type: "text" as const, text: "Be more concise" }],
    eventId: randomUUID(),
    range: { start: 0, end: 7 },
  };
  const threadId = await sendAuto(owner, {
    prompt: "first prompt",
    model: null,
    userMessage: {
      version: 1,
      parts: [{ type: "text", text: "first prompt" }, feedback],
    },
  });
  await sendAuto(owner, { prompt: "second prompt", threadId, model: null });
  await flushWaitUntilForTest();
  return { owner, elsewhere, feedback, threadId };
}

async function coldStartRows(owner: ApiTestUser, threadId: string) {
  const cold = await accept(
    events(owner).rows({
      headers,
      params: { threadId },
      query: { sinceSeqId: 0 },
    }),
    [200],
  );
  const rows = cold.body.rows;
  const [first, second] = rows;
  if (!first || !second) {
    throw new Error("Expected at least two raw rows");
  }
  return { rows, first, second };
}

describe("chat event snapshot read endpoints", () => {
  it("chat-event-snapshot-001 (1/4) serves cold-start rows with the canonical feedback source", async () => {
    const { owner, feedback, threadId } = await threadWithFeedbackPrompts();

    const { first } = await coldStartRows(owner, threadId);

    expect(first.eventType).toBe("input.prompt");
    expect(first.payload?.userMessage).toMatchObject({
      parts: expect.arrayContaining([
        expect.objectContaining({
          type: "feedback",
          eventId: feedback.eventId,
          range: feedback.range,
        }),
      ]),
    });
  });

  it("chat-event-snapshot-001 (2/4) pages exactly the later rows from the first row's paired cursor", async () => {
    const { owner, threadId } = await threadWithFeedbackPrompts();
    const { rows, first } = await coldStartRows(owner, threadId);

    const paired = await accept(
      events(owner).rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: first.seqId, sinceEventId: first.id },
      }),
      [200],
    );

    expect(paired.body.rows).toStrictEqual(rows.slice(1));
    for (const row of paired.body.rows) {
      expect(chatEventRowSchema.safeParse(row).success).toBeTruthy();
      expect(row.chatThreadId).toBe(threadId);
    }
    expect(
      paired.body.rows.filter((row) => {
        return row.eventType === "input.prompt";
      }),
    ).toHaveLength(1);
    const last = paired.body.rows.at(-1);
    if (!last) {
      throw new Error("Expected rows after the first cursor");
    }
    expect(paired.body.cursor).toStrictEqual({
      lastEventId: last.id,
      lastSeqId: last.seqId,
    });
  });

  it("chat-event-snapshot-001 (3/4) expires mismatched and unknown cursor pairs", async () => {
    const { owner, threadId } = await threadWithFeedbackPrompts();
    const { rows, first, second } = await coldStartRows(owner, threadId);
    const last = rows.at(-1);
    if (!last) {
      throw new Error("Expected a final raw row");
    }
    const ownerEvents = events(owner);

    const mismatched = await accept(
      ownerEvents.rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: first.seqId, sinceEventId: second.id },
      }),
      [410],
    );
    const unknown = await accept(
      ownerEvents.rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: last.seqId + 1000, sinceEventId: randomUUID() },
      }),
      [410],
    );

    for (const response of [mismatched, unknown]) {
      expect(response.body.error).toMatchObject({
        code: "CHAT_EVENTS_EXPIRED",
        message: "Chat events cursor has expired",
      });
    }
  });

  it("chat-event-snapshot-001 (4/4) hides the rows and snapshot from the user's other workspace", async () => {
    const { elsewhere, threadId } = await threadWithFeedbackPrompts();
    const otherWorkspace = events(elsewhere);

    const rows = await accept(
      otherWorkspace.rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: 0 },
      }),
      [404],
    );
    const snapshot = await accept(
      otherWorkspace.snapshot({ headers, params: { threadId } }),
      [404],
    );

    for (const response of [rows, snapshot]) {
      expect(response.body.error.code).toBe("NOT_FOUND");
    }
  });
});

test("ignores a cross-thread replay until the thread has an event to snapshot", async () => {
  const operator = await setupApp({
    context,
    routes: [
      ...cronProjectChatEventSearchRoutes,
      ...cronSnapshotChatEventsRoutes,
    ],
    isolatePg: true,
  });
  const cronHeaders = { authorization: `Bearer ${env("CRON_SECRET")}` };
  const archive = async () => {
    await accept(
      operator(cronProjectChatEventSearchContract).project({
        headers: cronHeaders,
      }),
      [200],
    );
    const result = await accept(
      operator(cronSnapshotChatEventsContract).snapshot({
        headers: cronHeaders,
      }),
      [200],
    );
    return result.body;
  };

  bdd.acceptStorageWrites();
  const owner = bdd.user();
  const input = {
    prompt: "First message",
    clientEventId: randomUUID(),
    model: null,
  };
  await sendAuto(owner, input);
  const { id: threadId } = await chat.createThread(owner, { model: null });
  await sendAuto(owner, { ...input, threadId });
  await flushWaitUntilForTest();

  await expect(archive()).resolves.toMatchObject({
    snapshots: 1,
    skippedFailedHeads: 0,
  });
  await expect(archive()).resolves.toMatchObject({ selectedCandidates: 0 });
  const snapshot = () => {
    return events(owner).snapshot({ headers, params: { threadId } });
  };
  const missing = await accept(snapshot(), [404]);
  expect(missing.body.error.code).toBe("CHAT_EVENT_SNAPSHOT_NOT_FOUND");

  await sendAuto(owner, { threadId, prompt: "New message", model: null });
  await flushWaitUntilForTest();
  const { first, rows } = await coldStartRows(owner, threadId);
  expect(first.seqId).toBeGreaterThan(1);
  await archive();
  const published = await accept(snapshot(), [200]);
  expect(published.body.lastEventId).toBe(rows.at(-1)?.id);
});
