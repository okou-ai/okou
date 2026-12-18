import { isStaffOrg } from "@okouai/core/staff-org";
import { createHash } from "node:crypto";
import { chatThreadInstantContract } from "@okouai/api-contracts/contracts/chat-threads";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatInstant } from "@okouai/db/schema/chat-instant";
import { command } from "ccstate";
import { and, eq, gt, inArray, sql } from "drizzle-orm";
import { delay } from "signal-timers";
import { parseRawRows } from "../../lib/db-raw-rows";
import { httpError, notFound, resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  appendCanonicalChatEventsSql,
  chatEventCommandResultSchema,
} from "../services/chat-event-append.service";
import { prepareChatEvent } from "../services/chat-event.service";
import { projectUserMessage } from "../services/chat-user-message.service";

export function instantHash(text: string) {
  return createHash("sha256").update(text.trim()).digest("hex");
}

const route = chatThreadInstantContract.resolve;
const body$ = bodyResultOf(route);
const unavailable = () => {
  return httpError(
    409,
    "CONFLICT",
    "No complete Instant answer. Continue the task normally.",
  );
};

// The command takes neither an event ID nor assistant text. Only a Run
// claiming the matching Web input can publish the server's completed text.
const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return notFound("Instant requires a Run");
  }
  const { runId, userId, orgId } = auth;
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable("Instant requires a staff organization");
  }
  const request = await get(body$);
  signal.throwIfAborted();
  if (!request.ok) {
    return request.response;
  }
  const db = get(db$);
  const [record] = await db
    .select({
      inputId: chatInstant.inputId,
      eventId: chatInstant.eventId,
      threadId: chatInstant.threadId,
      answer: chatInstant.answer,
      hash: chatInstant.promptHash,
      payload: chatEvents.payload,
    })
    .from(chatEvents)
    .innerJoin(
      chatInstant,
      and(
        eq(chatEvents.revokesEventId, chatInstant.inputId),
        eq(chatEvents.chatThreadId, chatInstant.threadId),
      ),
    )
    .where(
      and(
        eq(chatEvents.runId, runId),
        eq(chatEvents.eventType, "input.prompt"),
        eq(chatEvents.contextType, "web"),
        eq(chatInstant.orgId, orgId),
        eq(chatInstant.userId, userId),
        gt(chatInstant.expiresAt, sql`now()`),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  if (
    !record?.payload?.userMessage ||
    instantHash(projectUserMessage(record.payload.userMessage).displayText) !==
      record.hash
  ) {
    return unavailable();
  }
  let text = record.answer;
  // The provider deadline is ten seconds. Never hold a DB connection
  // between reads, including when the browser has abandoned the stream.
  for (let i = 0; text === null && i < 40; i++) {
    await delay(250, { signal });
    const [row] = await db
      .select({ answer: chatInstant.answer })
      .from(chatInstant)
      .where(eq(chatInstant.inputId, record.inputId));
    signal.throwIfAborted();
    if (!row) {
      return unavailable();
    }
    text = row.answer;
  }
  signal.throwIfAborted();
  if (!text?.trim()) {
    return unavailable();
  }
  const { eventId, threadId } = record;
  if (request.data.action === "finish") {
    const event = prepareChatEvent({
      id: eventId,
      chatThreadId: threadId,
      runId,
      eventType: "output.message",
      content: text,
    });
    const eligible = sql`EXISTS (SELECT 1 FROM ${activeAgentRuns}
      WHERE ${and(eq(activeAgentRuns.runId, runId), inArray(activeAgentRuns.status, ["pending", "running"]), eq(activeAgentRuns.chatThreadId, threadId), eq(activeAgentRuns.userId, userId), eq(activeAgentRuns.orgId, orgId))} FOR UPDATE)
      AND NOT EXISTS (SELECT 1 FROM ${chatEvents}
      WHERE ${eq(chatEvents.runId, runId)} AND (${chatEvents.eventType} IN ('output.message','output.error','run.cancelled','run.failed','run.completed')
      OR (${chatEvents.eventType}='input.prompt' AND ${chatEvents.revokesEventId} IS DISTINCT FROM ${record.inputId}::uuid)))`;
    const inserted = parseRawRows(
      chatEventCommandResultSchema,
      await set(writeDb$).execute(
        appendCanonicalChatEventsSql([event.row], "id", eligible),
      ),
    );
    if (!inserted.length) {
      return unavailable();
    }
  }
  return { status: 200 as const, body: { eventId, text } };
});

export const resolveInstantRoutes: readonly RouteEntry[] = [
  {
    route,
    handler: authRoute(
      {
        accept: ["agent"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
        acceptAnySandboxCapability: true,
      },
      resolve$,
    ),
  },
];
