import { dispatchChatAction$ } from "./dispatch-chat-action";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { alias } from "drizzle-orm/pg-core";
import { env } from "../../lib/env";
import { parseRawRows } from "../../lib/db-raw-rows";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$, writeDb$ } from "../external/db";
import { loadChatAction$ } from "./chat-actions";
import { decisionWrite$, type ActionRow } from "./chat-action-continuation";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";

// A proposal must have been published by the same run that issued it.
// The ID in the path is never sufficient to select a mailbox or a workflow.
export const gmailAction$ = command(
  async ({ get, set }, threadId: string, id: string, signal: AbortSignal) => {
    const current = await set(
      loadChatAction$,
      get(organizationAuthContext$),
      id,
      signal,
    );
    signal.throwIfAborted();
    if (
      !current ||
      current.row.chatThreadId !== threadId ||
      !current.row.sourceInputEventId ||
      (current.view.status !== "pending" && current.row.outcome !== "approved")
    ) {
      return;
    }
    const input = alias(chatEvents, "action_origin");
    const url = new URL("/actions/" + id, env("APP_URL")).href;
    const outputs = await get(db$)
      .select({ content: canonicalChatEventContent() })
      .from(chatEvents)
      .innerJoin(
        input,
        and(
          eq(input.runId, chatEvents.runId),
          eq(input.chatThreadId, chatEvents.chatThreadId),
        ),
      )
      .where(
        and(
          eq(input.id, current.row.sourceInputEventId),
          eq(chatEvents.chatThreadId, threadId),
          eq(chatEvents.eventType, "output.message"),
        ),
      );
    signal.throwIfAborted();
    if (
      !outputs.some((output) => {
        return output.content?.split("\n").some((line) => {
          const value = line.trim();
          return (
            value === url || /^\[[^\]]+\]\(([^)]+)\)$/u.exec(value)?.[1] === url
          );
        });
      })
    ) {
      return;
    }
    return { row: current.row, request: current.view.request, url };
  },
);

export const completeGmailAction$ = command(
  async (
    { set },
    row: ActionRow,
    {
      id,
      message,
      trigger,
    }: {
      id: string;
      message: UserMessageInputDocument;
      trigger?: { name: string; mailbox?: string | null };
    },
    signal: AbortSignal,
  ) => {
    if (row.outcome) {
      return row.continuationEventId === id;
    }
    const write = await set(
      decisionWrite$,
      row,
      { choice: "approve" },
      signal,
      { id, message },
    );
    signal.throwIfAborted();
    if (!write) {
      return false;
    }
    const facts = trigger
      ? sql`jsonb_build_object('trigger',${JSON.stringify(trigger)}::jsonb)`
      : undefined;
    const [result] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(
        sql`WITH claimed AS (${write.claim(sql`TRUE`, facts)})${write.continuation} SELECT id FROM claimed`,
      ),
    );
    signal.throwIfAborted();
    if (result && row.chatThreadId) {
      await set(dispatchChatAction$, row.orgId, row.chatThreadId, signal);
      return true;
    }
    const replay = await set(loadChatAction$, row, row.id, signal);
    return replay?.row.continuationEventId === id;
  },
);
