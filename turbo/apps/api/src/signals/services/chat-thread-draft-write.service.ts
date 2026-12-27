import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import type { SuggestionPreset } from "@okouai/api-contracts/validators/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import type {
  ChatThreadDraftAttachments,
  ChatThreadDraftReplacement,
  ChatThreadDraftUserMessage,
} from "@okouai/db/jsonb-contracts/chat-thread";
import { chatThreadDrafts } from "@okouai/db/schema/chat-thread-draft";
import { and, eq, type SQL, sql } from "drizzle-orm";

import { command } from "ccstate";
import { boolean, object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { publishThreadListChanged$ } from "../external/realtime";
import { writeDb$ } from "../external/db";
import { repairUserMessageText } from "./chat-user-message.service";

interface ChatThreadDraftWrite {
  readonly snapshot?: {
    draftYdoc: string;
    draftEpoch: number;
    draftRevision: number;
    sent: boolean;
    draftReplacement?: ChatThreadDraftReplacement;
  };
  readonly legacyMemberDraft?: boolean;
  readonly orgId: string;
  readonly chatThreadId: string;
  readonly userId: string;
  readonly draftUserMessage: UserMessageInputDocument | null;
  readonly suggestionPreset?: SuggestionPreset;
  readonly draftAttachments: ChatThreadDraftAttachments | null;
}

// Only an accepted write can publish. A failed revision check returns no
// row, and ordinary typing never writes the hot thread or reserves a seqId.
function draftWriteStatement(
  draft: ChatThreadDraftWrite,
  write: SQL,
  hasDraft: boolean,
) {
  const mutation = chatThreadMutation({
    kind: "update",
    name: "draft_indicator",
    set: { hasDraft },
    where: sql`${and(
      eq(chatThreads.id, draft.chatThreadId),
      eq(chatThreads.userId, draft.userId),
      chatThreadOrganizationPredicate(draft.orgId),
      eq(chatThreads.hasDraft, !hasDraft),
      sql`EXISTS (SELECT 1 FROM saved_draft)`,
    )}`,
    events: [
      { kind: "sort_touched", hasDraft, createdAt: sql`t.last_message_at` },
    ],
  });
  return sql`
    WITH ${write}, ${mutation.sql}
    SELECT EXISTS (SELECT 1 FROM thread_published) AS published FROM saved_draft
  `;
}

const draftReceipt = object({ published: boolean() });

export const persistChatThreadDraft$ = command(
  (
    { set },
    draft: ChatThreadDraftWrite,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const scopedThread = and(
      eq(chatThreads.id, draft.chatThreadId),
      draft.legacyMemberDraft
        ? undefined
        : eq(chatThreads.userId, draft.userId),
      chatThreadOrganizationPredicate(draft.orgId),
    );
    const commit = async (write: SQL, hasDraft: boolean) => {
      const [saved] = parseRawRows(
        draftReceipt,
        await db.execute(draftWriteStatement(draft, write, hasDraft)),
      );
      signal.throwIfAborted();
      if (saved?.published) {
        await set(publishThreadListChanged$, {
          userId: draft.userId,
          orgId: draft.orgId,
        });
      }
      return saved !== undefined;
    };
    if (draft.draftUserMessage === null) {
      // A legacy clear succeeds even for an already empty thread.
      const parent = db
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .where(scopedThread);
      const cleared = db
        .delete(chatThreadDrafts)
        .where(
          and(
            eq(chatThreadDrafts.chatThreadId, draft.chatThreadId),
            eq(chatThreadDrafts.userId, draft.userId),
            sql`EXISTS (SELECT 1 FROM draft_parent)`,
          ),
        )
        .returning({ id: chatThreadDrafts.chatThreadId });
      return commit(
        sql`draft_parent AS (${parent.getSQL()}),
        cleared(id) AS (${cleared.getSQL()}),
        saved_draft AS (SELECT id FROM draft_parent LEFT JOIN cleared USING (id))`,
        false,
      );
    }
    const document = repairUserMessageText(draft.draftUserMessage);
    const draftUserMessage: ChatThreadDraftUserMessage = draft.suggestionPreset
      ? {
          version: 1,
          parts: [
            ...document.parts,
            { type: "suggestion_preset", preset: draft.suggestionPreset },
          ],
        }
      : document;
    const { sent, draftReplacement, ...snapshot } = draft.snapshot ?? {
      draftYdoc: null,
      draftEpoch: 0,
      draftRevision: 0,
      sent: false,
      draftReplacement: null,
    };
    const saved = db
      .insert(chatThreadDrafts)
      .select(
        db
          .select({
            chatThreadId: chatThreads.id,
            userId: sql`${draft.userId}::text`
              .mapWith(chatThreadDrafts.userId)
              .as("user_id"),
            draftUserMessage:
              sql`${sql.param(draftUserMessage, chatThreadDrafts.draftUserMessage)}::jsonb`
                .mapWith(chatThreadDrafts.draftUserMessage)
                .as("draft_user_message"),
            draftAttachments:
              sql`${sql.param(draft.draftAttachments, chatThreadDrafts.draftAttachments)}::jsonb`
                .mapWith(chatThreadDrafts.draftAttachments)
                .as("draft_attachments"),
            draftYdoc: sql`${snapshot.draftYdoc}::text`
              .mapWith(chatThreadDrafts.draftYdoc)
              .as("draft_ydoc"),
            draftEpoch: sql`${snapshot.draftEpoch}::integer`
              .mapWith(chatThreadDrafts.draftEpoch)
              .as("draft_epoch"),
            draftRevision: sql`${snapshot.draftRevision}::integer`
              .mapWith(chatThreadDrafts.draftRevision)
              .as("draft_revision"),
            draftReplacement:
              sql`${sql.param(draftReplacement ?? null, chatThreadDrafts.draftReplacement)}::jsonb`
                .mapWith(chatThreadDrafts.draftReplacement)
                .as("draft_replacement"),
            createdAt: sql`now()`
              .mapWith(chatThreadDrafts.createdAt)
              .as("created_at"),
            updatedAt: sql`now()`
              .mapWith(chatThreadDrafts.updatedAt)
              .as("updated_at"),
          })
          .from(chatThreads)
          .where(scopedThread),
      )
      .onConflictDoUpdate({
        target: [chatThreadDrafts.chatThreadId, chatThreadDrafts.userId],
        setWhere: draft.snapshot
          ? eq(chatThreadDrafts.draftRevision, draft.snapshot.draftRevision - 1)
          : undefined,
        set: {
          ...snapshot,
          // Ordinary edits omit this column. On delivery keep the edit identity
          // for lost responses, but drop the previous epoch's signed content.
          draftReplacement: sent
            ? sql`${chatThreadDrafts.draftReplacement} - 'sync'`
            : draftReplacement,
          draftUserMessage,
          draftAttachments: draft.draftAttachments,
          updatedAt: sql`now()`,
        },
      })
      .returning({ id: chatThreadDrafts.chatThreadId });
    return commit(
      sql`saved_draft AS (${saved.getSQL()})`,
      draftUserMessage.parts.length > 0,
    );
  },
);

/** Removes a thread's saved draft; a thread without one is a no-op. */
export const deleteChatThreadDraft$ = command(
  async ({ set }, chatThreadId: string, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    await set(writeDb$)
      .delete(chatThreadDrafts)
      .where(eq(chatThreadDrafts.chatThreadId, chatThreadId));
    signal.throwIfAborted();
  },
);
