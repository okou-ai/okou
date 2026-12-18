import { isStaffOrg } from "@okouai/core/staff-org";
import { randomUUID } from "node:crypto";
import { chatInstant } from "@okouai/db/schema/chat-instant";
import { instantHash, resolveInstantRoutes } from "./run-instant";
import { chatThreadInstantContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { userBehaviorCount } from "@okouai/db/schema/user-behavior-count";
import { command, computed } from "ccstate";
import { and, desc, eq, inArray, lt, sql } from "drizzle-orm";
import {
  chatThreadNotFound,
  httpError,
  resourceUnavailable,
  providerUnavailable,
} from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  previewTextStream,
  requestInstantPreview,
} from "../external/instant-preview";
import type { RouteEntry } from "../route-entry";
import { projectUserMessage } from "../services/chat-user-message.service";
import { openRouterKey$ } from "../services/openrouter-key";
import { OKOU_IDENTITY_PROMPT } from "../services/personal-scope-prompt";
import { RESTRICTED_EXPLICIT_CONTENT_PROMPT } from "../services/thread-run-prompt/runtime";
import { waitUntil } from "../context/wait-until";
import { createDeferredPromise, settleIncludingAbort } from "../utils";

const preview = chatThreadInstantContract.preview;
const body$ = bodyResultOf(preview);
const params$ = pathParamsOf(preview);
const instructions = [
  OKOU_IDENTITY_PROMPT,
  "Give a complete, self-contained answer in the user's language if possible. Write under 300 characters of useful plain text. No tools, links, promises, or claims of actions taken. Do not invent live facts. If the draft is unclear or requires external information, return no text.",
  RESTRICTED_EXPLICIT_CONTENT_PROMPT,
].join("\n\n");

// Only use the last completed turn's visible text, never tool events, files,
// hidden prompts or credentials. No Runner or connector work on this path.
const history$ = computed(async (get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { id } = get(params$);
  const rows = await get(db$)
    .select({
      kind: chatEvents.eventType,
      payload: chatEvents.payload,
    })
    .from(chatThreads)
    .innerJoin(
      lastThreadRunMeta,
      eq(lastThreadRunMeta.chatThreadId, chatThreads.id),
    )
    .innerJoin(
      chatEvents,
      and(
        eq(chatEvents.chatThreadId, chatThreads.id),
        eq(chatEvents.runId, lastThreadRunMeta.lastRunId),
      ),
    )
    .where(
      and(
        eq(chatThreads.id, id),
        eq(chatThreads.orgId, orgId),
        eq(chatThreads.userId, userId),
        eq(chatThreads.archived, false),
        eq(chatEvents.orgId, orgId),
        eq(chatEvents.userId, userId),
        inArray(chatEvents.eventType, ["input.prompt", "output.message"]),
      ),
    )
    .orderBy(desc(chatEvents.seqId))
    .limit(4);
  return rows.reverse().map(({ kind, payload }) => {
    const user = kind === "input.prompt";
    const text =
      user && payload?.userMessage
        ? projectUserMessage(payload.userMessage).displayText
        : payload?.content;
    return {
      role: user ? "user" : "assistant",
      content: (text ?? "").slice(-1200),
    };
  });
});

// Cap speculative provider spend even for clients that bypass the composer.
const reservePreview$ = command(async ({ get, set }) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const behaviorKey = "instant_preview_" + nowDate().toISOString().slice(0, 10);
  const rows = await set(writeDb$)
    .insert(userBehaviorCount)
    .values({ orgId, userId, behaviorKey, count: 1 })
    .onConflictDoUpdate({
      target: [
        userBehaviorCount.orgId,
        userBehaviorCount.userId,
        userBehaviorCount.behaviorKey,
      ],
      set: { count: sql`${userBehaviorCount.count} + 1`, lastAt: sql`now()` },
      setWhere: lt(userBehaviorCount.count, 300),
    })
    .returning({ count: userBehaviorCount.count });
  return rows.length > 0;
});

// The stream only resolves a value. The command owns the write, including
// when the provider aborts before a complete answer is available.
const storeAnswer$ = command(
  async ({ set }, inputId: string, result: Promise<string>) => {
    const answer = await settleIncludingAbort(result);
    await set(writeDb$)
      .update(chatInstant)
      .set({ answer: answer.ok ? answer.value : "" })
      .where(eq(chatInstant.inputId, inputId));
  },
);

const preview$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store, no-transform");
  const { orgId, userId, tokenType } = get(organizationAuthContext$);
  if (tokenType !== "session") {
    return chatThreadNotFound();
  }
  // This is a spend boundary. Lab overrides never grant provider access.
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable("Instant requires a staff organization");
  }
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const [history, key] = await Promise.all([
    get(history$),
    get(openRouterKey$),
  ]);
  signal.throwIfAborted();
  if (!history.length) {
    return chatThreadNotFound();
  }
  if (!key) {
    return providerUnavailable("Instant preview unavailable");
  }
  if (!(await set(reservePreview$))) {
    return httpError(429, "RATE_LIMITED", "Daily preview limit reached");
  }
  const inputId = body.data.inputId ?? randomUUID();
  const eventId = randomUUID();
  if (body.data.streamEvents) {
    const [inserted] = await set(writeDb$)
      .insert(chatInstant)
      .values({
        inputId,
        eventId,
        orgId,
        userId,
        threadId: get(params$).id,
        promptHash: instantHash(body.data.text),
        expiresAt: sql`now() + interval '15 minutes'`,
      })
      .onConflictDoNothing()
      .returning({ inputId: chatInstant.inputId });
    signal.throwIfAborted();
    if (!inserted) {
      return httpError(409, "CONFLICT", "Instant input already used");
    }
  }
  const owner = AbortSignal.any([
    signal,
    get(request$).raw.signal,
    AbortSignal.timeout(10_000),
  ]);
  const answer = body.data.streamEvents
    ? createDeferredPromise<string>(owner)
    : undefined;
  const stored = answer
    ? set(storeAnswer$, inputId, answer.promise)
    : undefined;
  if (stored) {
    waitUntil(stored);
  }
  const handoff = answer
    ? {
        inputId,
        eventId,
        async settle(text: string) {
          if (!answer.settled()) {
            answer.resolve(text);
          }
          await stored;
        },
      }
    : undefined;
  const result = await settleIncludingAbort(
    requestInstantPreview(
      key,
      [
        { role: "system", content: instructions },
        ...history,
        { role: "user", content: body.data.text },
      ],
      owner,
    ),
  );
  signal.throwIfAborted();
  if (!result.ok || !result.value.ok || !result.value.body) {
    await handoff?.settle("");
    signal.throwIfAborted();
    if (result.ok) {
      await result.value.body?.cancel();
    }
    return providerUnavailable("Instant preview unavailable");
  }
  return new Response(previewTextStream(result.value.body, handoff), {
    headers: {
      "Content-Type": "application/x-ndjson",
      "Cache-Control": "private, no-store, no-transform",
      "X-Accel-Buffering": "no",
    },
  });
});

export const chatThreadInstantRoutes: readonly RouteEntry[] = [
  ...resolveInstantRoutes,
  {
    route: preview,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      preview$,
    ),
  },
];
