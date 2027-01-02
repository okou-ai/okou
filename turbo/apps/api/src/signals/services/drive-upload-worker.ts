import { command } from "ccstate";
import { and, asc, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import { driveAnswerSchema } from "@okouai/api-contracts/validators/drive-review";
import {
  driveProgressSchema,
  type DriveProgress,
} from "@okouai/api-contracts/validators/chat-actions";
import type { ChatActionDialog } from "@okouai/api-contracts/contracts/chat-actions";
import { backgroundJobs as jobs } from "@okouai/db/schema/background-job";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { setAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";
import { hasChatLaunchTail, publishDriveUpload } from "../external/chat-launch";
import {
  publishChatActionResolvedSafely$,
  publishChatThreadDetailChangedSafely$,
} from "../external/realtime";
import { settle } from "../utils";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import {
  backgroundJobActiveLease,
  backgroundJobClaimableWhere,
  backgroundJobDatabaseNow,
  type ClaimedBackgroundJob,
} from "./background-job.service";
import {
  claimBackgroundJob$,
  transitionBackgroundJob$,
} from "./background-job-command.service";
import {
  decisionWrite$,
  ownerCondition,
  sourceQuery,
  type ActionRow,
} from "./chat-action-continuation";
import { loadChatAction$ } from "./chat-actions";
import { dispatchChatAction$ } from "./dispatch-chat-action";
import {
  driveJob,
  notifyDriveUpload$,
  selectedDriveUploadAccount$,
} from "./drive-upload-action";
import {
  syncArtifactToGoogleDrive$,
  type DriveSaveResponse,
} from "./google-drive-artifact-sync.service";

type Batch = NonNullable<ChatActionDialog["driveUpload"]>;
type File = Batch["files"][number];
const inputSchema = object({
  authorizedConnectionId: uuid().optional(),
  answer: driveAnswerSchema.optional(),
});

// Resolve missing large-file consent before sending smaller originals.
// An answered Google challenge is scoped to the exact original that paused.
function nextOriginal(batch: Batch, progress: DriveProgress) {
  const waiting = batch.files.filter((file) => {
    return progress.files[file.id] !== "uploaded";
  });
  return (
    waiting.find((file) => {
      return progress.files[file.id] === "queued";
    }) ??
    waiting.find((file) => {
      return file.resumable;
    }) ??
    waiting[0]
  );
}

function recordResult(
  claim: DriveProgress,
  fileId: string,
  response: DriveSaveResponse | undefined,
) {
  const progress: DriveProgress = {
    revision: claim.revision + 1,
    files: { ...claim.files },
  };

  if (response?.status === 200) {
    progress.files[fileId] = "uploaded";
  } else if (
    response?.status === 403 &&
    ("approval" in response.body || "oauth" in response.body)
  ) {
    progress.files[fileId] = "review";
    progress.review = {
      fileId,
      ...("approval" in response.body
        ? { approval: response.body.approval }
        : { oauth: response.body.oauth }),
    };
  } else if (
    response?.status === 503 &&
    response.body.error.code === "GOOGLE_DRIVE_UPLOAD_UNAVAILABLE"
  ) {
    progress.files[fileId] = "failed";
  } else {
    progress.files[fileId] =
      !response || response.status === 503 ? "unconfirmed" : "refused";
  }

  return progress;
}

// Each receipt is durable before another file can start. If delivery stops
// between files the ordinary background-job consumer picks up the next one.
// An in-flight write with no receipt is never sent again.
const persistProgress$ = command(
  async (
    { set },
    job: ClaimedBackgroundJob,
    progress: DriveProgress,
    advance: boolean,
    signal: AbortSignal,
  ) => {
    const updated = await set(writeDb$)
      .update(jobs)
      .set({
        checkpoint: progress,
        input: sql`${jobs.input} - 'answer'`,
        status: advance ? "pending" : "completed",
        availableAt: backgroundJobDatabaseNow,
        updatedAt: backgroundJobDatabaseNow,
        completedAt: advance ? null : backgroundJobDatabaseNow,
        leaseId: null,
        leaseExpiresAt: null,
      })
      .where(backgroundJobActiveLease(job));
    signal.throwIfAborted();
    if (!updated.rowCount) {
      return false;
    }
    await set(notifyDriveUpload$, job, job.id);
    signal.throwIfAborted();
    return advance;
  },
);

const uploadOne$ = command(
  async (
    { set },
    job: ClaimedBackgroundJob,
    row: ActionRow,
    { file, progress }: { file: File; progress: DriveProgress },
    signal: AbortSignal,
  ) => {
    const threadId = row.chatThreadId;
    const batch = row.dialog.driveUpload;
    const args = row.arguments;
    if (!threadId || !batch || !("fileIds" in args) || !("folderId" in args)) {
      return false;
    }
    const account = await set(
      selectedDriveUploadAccount$,
      row,
      args.connectionId,
      threadId,
      signal,
    );
    signal.throwIfAborted();
    if (
      !account ||
      account.account !== batch.account ||
      account.email !== batch.email
    ) {
      return set(
        persistProgress$,
        job,
        {
          revision: progress.revision + 1,
          files: { ...progress.files, [file.id]: "refused" },
        },
        false,
        signal,
      );
    }
    const input = inputSchema.parse(job.input);
    const claim: DriveProgress = {
      revision: progress.revision + 1,
      files: { ...progress.files, [file.id]: "uploading" },
    };
    // The normal claim covers setup. A streamed original may outlive that
    // minute. An expired transfer lease only permits reconciliation.
    const held = await set(writeDb$)
      .update(jobs)
      .set({
        checkpoint: claim,
        updatedAt: backgroundJobDatabaseNow,
        leaseExpiresAt: sql`${backgroundJobDatabaseNow} + interval '30 minutes'`,
      })
      .where(
        and(
          backgroundJobActiveLease(job),
          sql`EXISTS (SELECT 1 FROM ${actions} WHERE ${ownerCondition(row, row.id)} AND outcome IS NULL
      AND opened_at IS NOT NULL AND expires_at>statement_timestamp()
      AND EXISTS (${sourceQuery(row)}))`,
        ),
      );
    signal.throwIfAborted();
    if (!held.rowCount) {
      return false;
    }
    await set(notifyDriveUpload$, row, row.id);
    signal.throwIfAborted();
    const saved = await settle(
      set(
        syncArtifactToGoogleDrive$,
        {
          orgId: row.orgId,
          userId: row.userId,
          chatThreadId: threadId,
          connectionId: args.connectionId,
          artifactId: file.id,
          mode: "original",
          answer: input.answer,
          authorizedConnectionId: file.resumable
            ? input.authorizedConnectionId
            : undefined,
          batch: {
            actionId: row.id,
            folderId: args.folderId,
            revision: file.revision,
            subject: account.subject,
          },
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    const receipt = recordResult(
      claim,
      file.id,
      saved.ok ? saved.value : undefined,
    );
    return set(
      persistProgress$,
      job,
      receipt,
      receipt.files[file.id] === "uploaded",
      signal,
    );
  },
);

// Only a complete set of receipts can resolve the action and enqueue the
// optional follow-up. Losing the response cannot enqueue a second input.
const finishBatch$ = command(
  async (
    { set },
    job: ClaimedBackgroundJob,
    row: ActionRow,
    signal: AbortSignal,
  ) => {
    const write = await set(decisionWrite$, row, { choice: "approve" }, signal);
    signal.throwIfAborted();
    if (!write || !row.chatThreadId) {
      return false;
    }
    const lease = backgroundJobActiveLease(job);
    const guard = sql`opened_at IS NOT NULL AND action_type='drive.upload' AND EXISTS (SELECT 1 FROM ${jobs} WHERE ${lease})`;
    const { rowCount } = await set(writeDb$)
      .execute(sql`WITH claimed AS (${write.claim(guard)})${write.continuation}
    UPDATE ${jobs} SET status='completed',lease_id=NULL,lease_expires_at=NULL,completed_at=${backgroundJobDatabaseNow},
      updated_at=${backgroundJobDatabaseNow},input='{}'::jsonb
    WHERE ${lease} AND EXISTS (SELECT 1 FROM claimed)`);
    signal.throwIfAborted();
    if (!rowCount) {
      return false;
    }
    await set(notifyDriveUpload$, row, row.id);
    signal.throwIfAborted();
    await set(publishChatActionResolvedSafely$, row, {
      actionId: row.id,
      status: "approved",
    });
    signal.throwIfAborted();
    await set(publishChatThreadDetailChangedSafely$, row, row.chatThreadId);
    signal.throwIfAborted();
    if (row.resumeOn === "approved") {
      await set(dispatchChatAction$, row.orgId, row.chatThreadId, signal);
    }
    return false;
  },
);

const processClaim$ = command(
  async (
    { set },
    job: ClaimedBackgroundJob,
    signal: AbortSignal,
  ): Promise<boolean> => {
    // Derive the actor from a committed member decision, never the tail payload.
    const member = await set(
      getMemberRoleAndUpdateCache$,
      job.orgId,
      job.userId,
      signal,
    );
    signal.throwIfAborted();
    if (member.kind === "member") {
      set(setAuthContext$, {
        tokenType: "session",
        userId: job.userId,
        orgId: job.orgId,
        orgRole: member.role,
      });
      const current = await set(loadChatAction$, job, job.id, signal);
      signal.throwIfAborted();
      const batch = current?.row.dialog.driveUpload;
      if (
        current?.row.openedAt &&
        current.view.status === "pending" &&
        current.row.actionType === "drive.upload" &&
        batch
      ) {
        const progress = driveProgressSchema.parse(job.checkpoint);
        const interrupted = batch.files.find((file) => {
          return progress.files[file.id] === "uploading";
        });
        if (interrupted) {
          return set(
            persistProgress$,
            job,
            recordResult(progress, interrupted.id, undefined),
            false,
            signal,
          );
        }
        const file = nextOriginal(batch, progress);
        return file
          ? set(uploadOne$, job, current.row, { file, progress }, signal)
          : set(finishBatch$, job, current.row, signal);
      }
    }
    await set(
      transitionBackgroundJob$,
      job,
      { kind: "fail", error: "Drive approval is no longer available" },
      signal,
    );
    signal.throwIfAborted();
    await set(notifyDriveUpload$, job, job.id);
    signal.throwIfAborted();
    return false;
  },
);

export const consumeDriveUpload$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    // Keep an invocation bounded. The next pending receipt stays eligible for cron.
    for (let i = 0; i < 16; i++) {
      const job = await set(
        claimBackgroundJob$,
        { ...driveJob, jobId: id },
        signal,
      );
      signal.throwIfAborted();
      if (!job || !(await set(processClaim$, job, signal))) {
        return;
      }
      signal.throwIfAborted();
    }
  },
);

// A tail event is only a wake-up. A missed event or interrupted invocation
// leaves the same durable job eligible for the existing recovery sweep.
export const processPendingDriveUploads$ = command(
  async ({ set }, signal: AbortSignal) => {
    const tail = hasChatLaunchTail();
    const pending = await set(writeDb$)
      .select({ id: jobs.id })
      .from(jobs)
      .where(backgroundJobClaimableWhere(driveJob))
      .orderBy(asc(jobs.availableAt), asc(jobs.id))
      .limit(tail ? 4 : 1);
    signal.throwIfAborted();
    for (const { id } of pending) {
      if (tail) {
        publishDriveUpload(id);
      } else {
        await set(consumeDriveUpload$, id, signal);
      }
      signal.throwIfAborted();
    }
    return pending.length;
  },
);
