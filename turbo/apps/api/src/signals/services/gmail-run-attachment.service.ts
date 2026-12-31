import { GMAIL_RUN_FILE_PREFIX } from "@okouai/api-contracts/validators/gmail-attachments";
import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  gt,
  inArray,
  lte,
  or,
  exists,
  notExists,
} from "drizzle-orm";
import { uuid } from "zod";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { gmailRunAttachments } from "@okouai/db/schema/gmail-run-attachment";
import type { RunAgentAuthContext } from "../../types/auth";
import { nowDate } from "../../lib/time";
import { normalizeWebUploadContentType } from "../../lib/uploads-constants";
import { writeDb$ } from "../external/db";
import { deleteS3Objects, signPresignedGetUrl$ } from "../external/s3";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { uploadInputFile$ } from "./input-file-upload.service";
import { privateArtifactsBucket } from "./private-artifact-storage.service";

const MAX_LIFETIME_MS = 24 * 60 * 60 * 1000;
const MAX_DOWNLOAD_SECONDS = 60;

function objectKey(id: string) {
  return `private-artifacts/gmail-inputs/${id}`;
}

// Workspace responses and Gmail attachments use the same private Run
// input handles. Retain the storage prefix for existing files and cleanup.
export const stagePrivateRunFiles$ = command(
  async (
    { set },
    owner: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly inputEventId: string;
    },
    files: readonly File[],
    signal: AbortSignal,
  ) => {
    const expiresAt = new Date(nowDate().getTime() + MAX_LIFETIME_MS);
    const items = files.map((file) => {
      return {
        file,
        row: { ...owner, id: randomUUID(), filename: file.name, expiresAt },
      };
    });
    // Record cleanup before touching R2. A cancelled, duplicate or partially
    // uploaded group can expire without ever becoming a readable Run input.
    await set(writeDb$)
      .insert(gmailRunAttachments)
      .values(
        items.map(({ row }) => {
          return row;
        }),
      );
    signal.throwIfAborted();
    const parts = [];
    for (const { row, file } of items) {
      const contentType = normalizeWebUploadContentType(file.type);
      await set(
        uploadInputFile$,
        {
          response: new Response(file.stream(), {
            headers: { "Content-Length": String(file.size) },
          }),
          key: objectKey(row.id),
          metadata: {},
          contentType,
          maxBytes: file.size,
        },
        signal,
      );
      signal.throwIfAborted();
      parts.push({
        type: "file" as const,
        fileId: GMAIL_RUN_FILE_PREFIX + row.id,
        filenameSnapshot: row.filename,
        contentType,
      });
    }
    return parts;
  },
);

// A private chat upload normally belongs to the whole account. These files
// instead belong to the one live Run that claimed the approved queue input.
export const gmailRunDownload$ = command(
  async (
    { set },
    auth: RunAgentAuthContext,
    handle: string,
    signal: AbortSignal,
  ) => {
    const id = handle.slice(GMAIL_RUN_FILE_PREFIX.length);
    if (!auth.orgId || !uuid().safeParse(id).success) {
      return null;
    }
    const [record] = await set(writeDb$)
      .select({
        expiresAt: gmailRunAttachments.expiresAt,
        filename: gmailRunAttachments.filename,
        message: canonicalChatEventUserMessage(),
      })
      .from(gmailRunAttachments)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.revokesEventId, gmailRunAttachments.inputEventId),
          eq(chatEvents.chatThreadId, gmailRunAttachments.chatThreadId),
          eq(chatEvents.eventType, "input.prompt"),
          eq(chatEvents.runId, auth.runId),
        ),
      )
      .innerJoin(
        activeAgentRuns,
        and(
          eq(activeAgentRuns.runId, auth.runId),
          eq(activeAgentRuns.chatThreadId, gmailRunAttachments.chatThreadId),
          eq(activeAgentRuns.userId, auth.userId),
          eq(activeAgentRuns.orgId, auth.orgId),
        ),
      )
      .where(
        and(
          eq(gmailRunAttachments.id, id),
          eq(gmailRunAttachments.userId, auth.userId),
          eq(gmailRunAttachments.orgId, auth.orgId),
          gt(gmailRunAttachments.expiresAt, nowDate()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    // Concurrent submissions have different file ids. Only the committed
    // message, never a losing attempt, grants access.
    if (
      !record?.message?.parts.some((part) => {
        return part.type === "file" && part.fileId === handle;
      })
    ) {
      return null;
    }
    const signingDate = nowDate();
    const expiresInSeconds = Math.min(
      MAX_DOWNLOAD_SECONDS,
      Math.floor((record.expiresAt.getTime() - signingDate.getTime()) / 1000),
    );
    if (expiresInSeconds < 1) {
      return null;
    }
    const url = await set(signPresignedGetUrl$, {
      key: objectKey(id),
      bucket: privateArtifactsBucket(),
      filename: record.filename,
      publicEndpoint: true,
      signingDate,
      expiresInSeconds,
      responseCacheControl: "private, no-store",
    });
    signal.throwIfAborted();
    return {
      url,
      downloadUrl: url,
      publicUrl: null,
      previewImageUrl: null,
      expiresAt: new Date(
        signingDate.getTime() + expiresInSeconds * 1000,
      ).toISOString(),
    };
  },
);

export const cleanupGmailRunAttachments$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const now = nowDate();
    // Leave a short grace period for in-flight uploads racing a winning
    // request. Unclaimed or interrupted uploads still expire unconditionally.
    const settledBefore = new Date(
      now.getTime() + MAX_LIFETIME_MS - 5 * 60 * 1000,
    );
    const finished = db
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, gmailRunAttachments.chatThreadId),
          eq(chatEvents.revokesEventId, gmailRunAttachments.inputEventId),
          notExists(
            db
              .select({ id: activeAgentRuns.runId })
              .from(activeAgentRuns)
              .where(eq(activeAgentRuns.runId, chatEvents.runId)),
          ),
        ),
      );
    const records = await db
      .select({ id: gmailRunAttachments.id })
      .from(gmailRunAttachments)
      .where(
        or(
          lte(gmailRunAttachments.expiresAt, now),
          and(
            lte(gmailRunAttachments.expiresAt, settledBefore),
            exists(finished),
          ),
        ),
      )
      .orderBy(asc(gmailRunAttachments.expiresAt))
      .limit(500);
    signal.throwIfAborted();
    if (records.length === 0) {
      return 0;
    }
    const ids = records.map(({ id }) => {
      return id;
    });
    await get(
      deleteS3Objects(privateArtifactsBucket(), ids.map(objectKey), signal),
    );
    signal.throwIfAborted();
    await db
      .delete(gmailRunAttachments)
      .where(inArray(gmailRunAttachments.id, ids));
    signal.throwIfAborted();
    return ids.length;
  },
);
