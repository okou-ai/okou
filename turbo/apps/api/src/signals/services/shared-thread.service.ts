import { openRouterKey$ } from "./openrouter-key";
import { privateArtifactRecords$ } from "./private-artifact-storage.service";
import {
  formatWorkflowRecap,
  readWorkflowRecap,
} from "@okouai/api-contracts/validators/workflow-recap";
import type {
  SharedThreadAudience,
  SharedThreadCard,
} from "@okouai/api-contracts/contracts/shared-thread-visibility";
import { randomUUID } from "node:crypto";
import type { SharedMessage } from "@okouai/api-contracts/contracts/shared-threads";
import { joinAll, onRejection, settle } from "../utils";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { artifacts } from "@okouai/db/schema/artifact";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { sharedThreads } from "@okouai/db/schema/shared-thread";
import type { SharedThreadMessageAttachments } from "@okouai/db/jsonb-contracts/shared-thread";
import { and, eq, sql } from "drizzle-orm";
import { command, state } from "ccstate";

import { isUniqueViolation } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import {
  sharedThreadArtifactAuthorUserId,
  sharedThreadArtifactLogicalKey,
} from "../../lib/shared-thread-artifact";
import { db$, writeDb$ } from "../external/db";
import {
  prepareSharedThreadMessageAttachments$,
  publishSharedThreadAttachments$,
  type SharedThreadAttachmentCopy,
} from "./shared-thread-attachments.service";
import { generateSharedThreadTitle } from "./chat-title.service";
import { projectSharedOptions } from "./shared-thread-options";
import {
  projectUserMessageForPublicShare,
  type PublicShareSegment,
} from "./chat-user-message.service";
import {
  canonicalChatEventRowContent,
  canonicalChatEventRowError,
  canonicalChatEventRowUserMessage,
} from "./canonical-chat-event-read.service";
import { readSelectedThreadEvents$ } from "./chat-event-history.service";
import {
  type SharedThreadArtifactInput,
  type SharedThreadArtifactPlan,
  prepareSharedThreadArtifacts$,
  SHARED_THREAD_LINK_LAYOUT_SEGMENT,
  SharedThreadArtifactUnavailable,
} from "./shared-thread-artifact-snapshot.service";
import {
  changeSharedThreadArtifactPhase$,
  initializeSharedThreadArtifacts$,
  removeSharedThreadArtifactCopies$,
  sharedThreadArtifactsReadable$,
} from "./shared-thread-artifacts.service";

const SHARED_THREAD_MAX_SERIALIZED_BYTES = 2 * 1024 * 1024;

export interface CreateSharedThreadArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
  readonly eventIds?: readonly string[];
  readonly events?: readonly {
    readonly id: string;
    readonly cards: readonly SharedThreadCard[];
  }[];
  readonly audience?: SharedThreadAudience;
  /** Client-generated ID, so the caller can copy the link before creation. */
  readonly id?: string;
}

type CreateSharedThreadResult =
  | { readonly kind: "created"; readonly id: string }
  | { readonly kind: "thread-not-found" }
  | { readonly kind: "invalid-options" }
  | { readonly kind: "no-shareable-messages" }
  | { readonly kind: "artifact-unavailable" }
  | { readonly kind: "too-large" }
  | { readonly kind: "id-conflict" };

interface SharedThreadSourceRow {
  readonly id: string;
  readonly eventType: ChatEventRow["eventType"];
  readonly content: string | null;
  readonly userMessage: ReturnType<typeof canonicalChatEventRowUserMessage>;
  readonly runId: string | null;
}

function isShareableEventType(row: ChatEventRow): row is ChatEventRow & {
  readonly eventType: "input.prompt" | "input.automation" | "output.message";
} {
  return (
    row.eventType === "input.prompt" ||
    row.eventType === "input.automation" ||
    row.eventType === "output.message"
  );
}

function localIndex(
  sourceId: string | null,
  indices: Map<string, number>,
): number | undefined {
  if (sourceId === null) {
    return undefined;
  }
  const existing = indices.get(sourceId);
  if (existing !== undefined) {
    return existing;
  }
  const next = indices.size;
  indices.set(sourceId, next);
  return next;
}

export const loadSelectedChatMessageRows$ = command(
  async (
    { set },
    args: {
      readonly threadId: string;
      readonly selectedEventIds: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<readonly SharedThreadSourceRow[]> => {
    const rows = await set(readSelectedThreadEvents$, args, signal);
    signal.throwIfAborted();
    return rows.flatMap((row) => {
      if (!isShareableEventType(row)) {
        return [];
      }
      if (
        row.eventType !== "output.message" &&
        row.runId === null &&
        row.revokesEventId !== null &&
        canonicalChatEventRowError(row) === null
      ) {
        return [];
      }
      return [
        {
          id: row.id,
          eventType: row.eventType,
          content: canonicalChatEventRowContent(row),
          userMessage: canonicalChatEventRowUserMessage(row),
          runId: row.runId,
        },
      ];
    });
  },
);

function sharedThreadMessageColumns(messages: readonly SharedMessage[]) {
  // Previous API readers validate messages strictly. Keep attachment metadata
  // outside that persisted shape so those readers can still serve the text.
  const messageAttachments: SharedThreadMessageAttachments = {};
  const persistedMessages = messages.map(({ attachments, ...message }) => {
    if (attachments !== undefined) {
      messageAttachments[message.messageIndex] = attachments;
    }
    return message;
  });
  return { messages: persistedMessages, messageAttachments };
}

const prepareSharedThreadMessages$ = command(
  async (
    { set },
    args: CreateSharedThreadArgs,
    rows: readonly SharedThreadSourceRow[],
    shareId: string,
    signal: AbortSignal,
  ): Promise<SharedThreadArtifactInput> => {
    const runIndices = new Map<string, number>();
    const attachmentCopies = new Map<string, SharedThreadAttachmentCopy>();
    const segmentsByMessage = new Map<number, readonly PublicShareSegment[]>();
    const messages: SharedMessage[] = [];
    const fileIds = rows.flatMap((row) => {
      return (
        row.userMessage?.parts.flatMap((part) => {
          return part.type === "file"
            ? [part.annotatedFileId ?? part.fileId]
            : [];
        }) ?? []
      );
    });
    const records = await set(privateArtifactRecords$, fileIds, signal);
    for (const row of rows) {
      const document =
        row.eventType === "output.message" ? null : row.userMessage;
      const projection = document
        ? projectUserMessageForPublicShare(document)
        : null;
      const content = projection?.content ?? row.content;
      const attachments = await set(
        prepareSharedThreadMessageAttachments$,
        {
          userId: args.userId,
          orgId: args.orgId,
          shareId,
          document,
          copies: attachmentCopies,
          records,
        },
        signal,
      );
      if (
        content === null ||
        (content.length === 0 && attachments.length === 0)
      ) {
        continue;
      }
      const card =
        row.eventType === "output.message" ? readWorkflowRecap(content) : null;
      const runIndex = localIndex(row.runId, runIndices);
      if (projection?.segments) {
        segmentsByMessage.set(messages.length, projection.segments);
      }
      messages.push({
        messageIndex: messages.length,
        role: row.eventType === "output.message" ? "assistant" : "user",
        content: card
          ? formatWorkflowRecap({
              version: 1,
              name: card.name,
              displayName: card.displayName,
              recap: card.recap,
            })
          : content,
        ...(attachments.length === 0 ? {} : { attachments }),
        ...(runIndex === undefined ? {} : { runIndex }),
      });
    }
    return { messages, attachmentCopies, segmentsByMessage };
  },
);

interface SharedThreadSnapshot {
  readonly id: string;
  readonly title: Promise<string>;
  readonly createdAt: Date;
  readonly messages: readonly SharedMessage[];
  readonly plan: SharedThreadArtifactPlan | null;
}

// Successful SQL receipts remain owned by their publication attempt, including
// cancellation after the response. Concurrent attempts never overwrite them.
const insertedSharedThreads$ = state<
  readonly {
    readonly publicationId: string;
    readonly id: string;
  }[]
>([]);

const insertSharedThreadIdentity$ = command(
  async (
    { set },
    args: CreateSharedThreadArgs,
    snapshot: SharedThreadSnapshot & { readonly publicationId: string },
    initialTitle: string,
    signal: AbortSignal,
  ) => {
    const { id, createdAt, messages, plan, publicationId } = snapshot;
    const database = set(writeDb$);
    const insertion = database
      .insert(sharedThreads)
      .values({
        id,
        userId: args.userId,
        orgId: args.orgId,
        hasArtifactSnapshot: plan !== null,
        sourceChatThreadId: args.threadId,
        title: initialTitle,
        ...sharedThreadMessageColumns(plan?.messages ?? messages),
        linkLayoutSegment: SHARED_THREAD_LINK_LAYOUT_SEGMENT,
        createdAt,
      })
      .returning({ id: sharedThreads.id });
    if (plan) {
      const inserted = (await insertion)[0];
      if (inserted) {
        set(insertedSharedThreads$, (previous) => {
          return [...previous, { publicationId, id: inserted.id }];
        });
      }
      signal.throwIfAborted();
      if (!inserted) {
        throw new Error("Shared thread insert did not return a row");
      }
    } else {
      // The ordinary share and its catalog entry are one SQL statement.
      // The CTE gates catalog creation on this request's actual insert.
      await database.execute(sql`
        WITH "created_shared_thread" AS ${insertion}
        INSERT INTO ${artifacts} (
          "id",
          "org_id",
          "author_user_id",
          "kind",
          "entity_id",
          "logical_key",
          "chat_thread_id",
          "display_kind",
          "title",
          "visibility",
          "category",
          "created_at",
          "updated_at"
        )
        SELECT
          ${randomUUID()}::uuid,
          ${args.orgId},
          ${sharedThreadArtifactAuthorUserId(args.userId)},
          'file',
          "created_shared_thread"."id",
          ${sharedThreadArtifactLogicalKey(id)},
          ${args.threadId}::uuid,
          'shared-thread',
          ${initialTitle},
          'private',
          'other',
          ${createdAt}::timestamp,
          ${createdAt}::timestamp
        FROM "created_shared_thread"
      `);
    }
    signal.throwIfAborted();
  },
);

const persistSharedThread$ = command(
  async (
    { get, set },
    args: CreateSharedThreadArgs,
    snapshot: SharedThreadSnapshot,
    signal: AbortSignal,
  ) => {
    const { id, title, plan } = snapshot;
    // In-memory ownership only, not another persisted idempotency protocol.
    const publicationId = randomUUID();
    let policyClaimed = false;
    async function persistAndPublish() {
      if (plan) {
        await set(initializeSharedThreadArtifacts$, plan, signal);
        policyClaimed = true;
      }
      const initialTitle = plan ? "Shared conversation" : await title;
      signal.throwIfAborted();
      await set(
        insertSharedThreadIdentity$,
        args,
        { ...snapshot, publicationId },
        initialTitle,
        signal,
      );
      if (plan) {
        await set(changeSharedThreadArtifactPhase$, plan, "copy", signal);
        const finalTitle = await title;
        signal.throwIfAborted();
        const updated = await set(writeDb$)
          .update(sharedThreads)
          .set({ title: finalTitle })
          .where(
            and(
              eq(sharedThreads.id, id),
              eq(sharedThreads.userId, args.userId),
            ),
          );
        signal.throwIfAborted();
        if ((updated.rowCount ?? 0) === 0) {
          throw new SharedThreadArtifactUnavailable();
        }
        await set(changeSharedThreadArtifactPhase$, plan, "publish", signal);
      }
    }
    return await onRejection(persistAndPublish(), async () => {
      if (plan && policyClaimed) {
        // Retain the identity if cleanup fails, so deletion can be retried.
        const cleanup = new AbortController();
        await (async () => {
          await set(
            removeSharedThreadArtifactCopies$,
            {
              id,
              userId: args.userId,
              orgId: args.orgId,
              linkLayoutSegment: SHARED_THREAD_LINK_LAYOUT_SEGMENT,
              hasArtifactSnapshot: true,
            },
            cleanup.signal,
          );
          if (
            get(insertedSharedThreads$).some((receipt) => {
              return (
                receipt.publicationId === publicationId && receipt.id === id
              );
            })
          ) {
            const database = set(writeDb$);
            const removed = database.$with("removed_shared_thread").as(
              database
                .delete(sharedThreads)
                .where(
                  and(
                    eq(sharedThreads.id, id),
                    eq(sharedThreads.userId, args.userId),
                    eq(sharedThreads.orgId, args.orgId),
                  ),
                )
                .returning({ id: sharedThreads.id }),
            );
            await database
              .with(removed)
              .delete(artifacts)
              .where(
                and(
                  eq(artifacts.logicalKey, sharedThreadArtifactLogicalKey(id)),
                  eq(
                    artifacts.authorUserId,
                    sharedThreadArtifactAuthorUserId(args.userId),
                  ),
                  eq(artifacts.orgId, args.orgId),
                ),
              );
            cleanup.signal.throwIfAborted();
          }
        })().finally(() => {
          cleanup.abort();
        });
      }
    });
  },
);

const prepareAndPersistSharedThread$ = command(
  async (
    { set },
    args: CreateSharedThreadArgs,
    snapshot: {
      readonly id: string;
      readonly input: SharedThreadArtifactInput;
      readonly title: Promise<string>;
    },
    signal: AbortSignal,
  ) => {
    const { id, title, input } = snapshot;
    const preparation = await settle(
      set(
        prepareSharedThreadArtifacts$,
        { ...args, threadId: id, ...input },
        signal,
      ),
      signal,
    );
    if (!preparation.ok) {
      if (preparation.error instanceof SharedThreadArtifactUnavailable) {
        return { kind: "artifact-unavailable" } as const;
      }
      throw preparation.error;
    }
    const { plan, messages: preparedMessages } = preparation.value;
    if (
      Buffer.byteLength(JSON.stringify(preparedMessages)) >
      SHARED_THREAD_MAX_SERIALIZED_BYTES
    ) {
      return { kind: "too-large" } as const;
    }
    if (args.audience === undefined) {
      await set(
        publishSharedThreadAttachments$,
        input.attachmentCopies.values(),
        signal,
      );
    }
    const publication = await settle(
      set(
        persistSharedThread$,
        args,
        {
          id,
          title,
          createdAt: nowDate(),
          messages: preparedMessages,
          plan,
        },
        signal,
      ),
      signal,
    );
    if (!publication.ok) {
      if (publication.error instanceof SharedThreadArtifactUnavailable) {
        return { kind: "artifact-unavailable" } as const;
      }
      if (args.id !== undefined && isUniqueViolation(publication.error)) {
        return { kind: "id-conflict" } as const;
      }
      throw publication.error;
    }
    return { kind: "created", id } as const;
  },
);

export const createSharedThread$ = command(
  async (
    { get, set },
    args: CreateSharedThreadArgs,
    signal: AbortSignal,
  ): Promise<CreateSharedThreadResult> => {
    const db = get(db$);
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!thread) {
      return { kind: "thread-not-found" };
    }
    if (args.id !== undefined) {
      const [existing] = await db
        .select({ id: sharedThreads.id })
        .from(sharedThreads)
        .where(eq(sharedThreads.id, args.id))
        .limit(1);
      signal.throwIfAborted();
      if (existing) {
        return { kind: "id-conflict" };
      }
    }

    const choices = new Map(
      args.events?.map(({ id, cards }) => {
        return [id.toLowerCase(), cards];
      }),
    );
    const selectedEventIds = args.eventIds
      ? [...new Set(args.eventIds)]
      : [...choices.keys()];
    const rows = await set(
      loadSelectedChatMessageRows$,
      {
        threadId: args.threadId,
        selectedEventIds,
      },
      signal,
    );
    signal.throwIfAborted();

    // Check every selected event before resolving any attachments or generating a title.
    if (
      args.events &&
      (choices.size !== args.events.length || choices.size !== rows.length)
    ) {
      return { kind: "invalid-options" };
    }
    const projected: SharedThreadSourceRow[] = [];
    for (const row of rows) {
      const cards = choices.get(row.id);
      if (row.eventType !== "output.message" || row.content === null) {
        if (cards?.length) {
          return { kind: "invalid-options" };
        }
        projected.push(row);
        continue;
      }
      const content = projectSharedOptions(row.content, cards);
      if (content === null) {
        return { kind: "invalid-options" };
      }
      projected.push({ ...row, content });
    }

    const shareId = args.id?.toLowerCase() ?? randomUUID();
    const prepared = await set(
      prepareSharedThreadMessages$,
      args,
      projected,
      shareId,
      signal,
    );
    const { messages } = prepared;

    if (messages.length === 0) {
      return { kind: "no-shareable-messages" };
    }
    const serializedMessages = JSON.stringify(messages);
    if (
      new TextEncoder().encode(serializedMessages).byteLength >
      SHARED_THREAD_MAX_SERIALIZED_BYTES
    ) {
      return { kind: "too-large" };
    }

    const title = generateSharedThreadTitle(
      await get(openRouterKey$),
      messages,
      signal,
    );
    // Join every started branch even when preparation fails or the request is
    // cancelled; no copy may outlive rollback and write into a revoked share.
    const [, result] = await joinAll([
      title,
      set(
        prepareAndPersistSharedThread$,
        args,
        { id: shareId, input: prepared, title },
        signal,
      ),
    ]);
    signal.throwIfAborted();
    return result;
  },
);

export const readSharedThread$ = command(
  async (
    { get, set },
    id: string,
    viewerId: string | undefined,
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({
        id: sharedThreads.id,
        title: sharedThreads.title,
        messages: sharedThreads.messages,
        messageAttachments: sharedThreads.messageAttachments,
        // Selects the stored shared-artifact layout of existing shares.
        linkLayoutSegment: sharedThreads.linkLayoutSegment,
        userId: sharedThreads.userId,
        orgId: sharedThreads.orgId,
        hasArtifactSnapshot: sharedThreads.hasArtifactSnapshot,
      })
      .from(sharedThreads)
      .where(eq(sharedThreads.id, id))
      .limit(1);
    signal.throwIfAborted();
    return row &&
      (await set(sharedThreadArtifactsReadable$, row, viewerId, signal))
      ? {
          id: row.id,
          title: row.title,
          messages: row.messages.map((message) => {
            const attachments = row.messageAttachments[message.messageIndex];
            return {
              ...message,
              ...(attachments === undefined ? {} : { attachments }),
            };
          }),
        }
      : null;
  },
);

export const readSharedThreadMeta$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({
        id: sharedThreads.id,
        userId: sharedThreads.userId,
        orgId: sharedThreads.orgId,
        hasArtifactSnapshot: sharedThreads.hasArtifactSnapshot,
        title: sharedThreads.title,
        // Selects the stored shared-artifact layout of existing shares.
        linkLayoutSegment: sharedThreads.linkLayoutSegment,
      })
      .from(sharedThreads)
      .where(eq(sharedThreads.id, id))
      .limit(1);
    signal.throwIfAborted();
    return row &&
      (await set(sharedThreadArtifactsReadable$, row, undefined, signal))
      ? {
          title: row.title,
        }
      : null;
  },
);
