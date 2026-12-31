import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import type {
  ChatAction,
  ChatActionDecision,
  ChatActionDialog,
  ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  driveProgressSchema,
  type DriveProgress,
} from "@okouai/api-contracts/validators/chat-actions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { backgroundJobs as jobs } from "@okouai/db/schema/background-job";
import { chatActionChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { backgroundJobDatabaseNow } from "./background-job.service";
import { hasChatLaunchTail, publishDriveUpload } from "../external/chat-launch";
import { publishMemberSignal$ } from "../external/realtime";
import { writeDb$ } from "../external/db";
import { organizationAuthContext$ } from "../auth/auth-context";
import {
  driveActionDenied$,
  matchingDriveOAuth$,
  resolveChatDriveAccount,
} from "./artifact-google-drive-authorization.service";
import { chatConnectorExecutionReadPlan } from "./chat-connector-execution";
import {
  ownerCondition,
  sourceQuery,
  type ActionOwner,
  type ActionRow,
} from "./chat-action-continuation";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { snapshotDriveFile$ } from "./google-drive-artifact-sync.service";
import { uploadFingerprint } from "./google-drive-review.service";
import { DRIVE_MCP, workspaceMcpOnly } from "./google-workspace-access";

type Request = Extract<ChatAction, { actionType: "drive.upload" }>;
type Review = Extract<ChatActionDecision, { choice: "drive.review" }>;
export const driveJob = {
  kind: "chat-drive-upload",
  handlerVersion: 1,
} as const;

const driveUploadEnabled$ = command(
  async ({ set }, owner: ActionOwner, signal: AbortSignal) => {
    const context = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    return (
      workspaceMcpOnly(context) &&
      isFeatureEnabled(FeatureSwitchKey.DriveUploadReview, context)
    );
  },
);

export const selectedDriveUploadAccount$ = command(
  async (
    { set },
    owner: ActionOwner,
    connectionId: string,
    threadId: string,
    signal: AbortSignal,
  ) => {
    const rows = await set(writeDb$)
      .select()
      .from(
        chatConnectorExecutionReadPlan(
          {
            kind: "chat",
            chatThreadId: threadId,
            orgId: owner.orgId,
            userId: owner.userId,
          },
          DRIVE_MCP,
        ).as("drive_batch_account"),
      );
    signal.throwIfAborted();
    if (
      resolveChatDriveAccount(rows, { threadId, connectionId }, true).type !==
        "resolved" ||
      (await set(driveActionDenied$, owner, "save", signal))
    ) {
      return;
    }
    const match = await set(matchingDriveOAuth$, owner, connectionId, signal);
    if (!match?.sourceSubject || !match.sourceEmail) {
      return;
    }
    return {
      account: uploadFingerprint(
        [match.sourceIssuer, match.sourceSubject],
        null,
      ),
      subject: match.sourceSubject,
      email: match.sourceEmail,
      memberConnectionId:
        match.connectionId && match.allowed && !match.needsReconnect
          ? match.connectionId
          : undefined,
    };
  },
);

// A Run may request a review. The card gets its facts from owned uploads and
// the selected Chat account, never from model-authored display text.
export const driveUploadDialog$ = command(
  async (
    { set },
    owner: ActionOwner,
    args: Request["arguments"],
    threadId: string,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!(await set(driveUploadEnabled$, owner, signal))) {
      return;
    }
    const account = await set(
      selectedDriveUploadAccount$,
      owner,
      args.connectionId,
      threadId,
      signal,
    );
    if (!account) {
      return;
    }
    const files = [];
    for (const fileId of args.fileIds) {
      const snapshot = await set(
        snapshotDriveFile$,
        { orgId: owner.orgId, userId: owner.userId, threadId, fileId },
        signal,
      );
      signal.throwIfAborted();
      if (!snapshot) {
        return;
      }
      files.push(snapshot);
    }
    return {
      title: "Upload to Google Drive",
      description: account.email,
      actions: [{ id: "approve", durations: [] }, { id: "deny" }],
      reviewRequired: true,
      details: [],
      driveUpload: {
        email: account.email,
        account: account.account,
        files,
        ...(files.some((file) => {
          return file.resumable;
        }) && account.memberConnectionId
          ? { memberConnectionId: account.memberConnectionId }
          : {}),
      },
    };
  },
);

function ownedJob(row: ActionRow) {
  return and(
    eq(jobs.id, row.id),
    eq(jobs.kind, driveJob.kind),
    eq(jobs.handlerVersion, driveJob.handlerVersion),
    eq(jobs.orgId, row.orgId),
    eq(jobs.userId, row.userId),
  );
}

// The issued snapshot is immutable. Only the job can add progress or request a
// provider response. Reading it must never start or resume a transfer.
export const currentDriveDialog$ = command(
  async (
    { set },
    row: ActionRow,
    issued: ChatActionDialog,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!issued.driveUpload || !(await set(driveUploadEnabled$, row, signal))) {
      return;
    }
    if (!row.openedAt) {
      return issued;
    }
    const [job] = await set(writeDb$)
      .select({ checkpoint: jobs.checkpoint, status: jobs.status })
      .from(jobs)
      .where(ownedJob(row));
    signal.throwIfAborted();
    if (!job || job.status === "failed") {
      return row.outcome ? { ...issued, actions: [] } : undefined;
    }
    const driveProgress = driveProgressSchema.parse(job.checkpoint);
    const review =
      driveProgress.review ||
      Object.values(driveProgress.files).includes("failed");
    return {
      ...issued,
      driveProgress,
      actions: review ? [{ id: "drive.review" }] : [],
    };
  },
);

export const notifyDriveUpload$ = command(
  ({ set }, owner: ActionOwner, id: string) => {
    return set(publishMemberSignal$, owner, chatActionChangedEvent(id));
  },
);

// Reserve the action and insert the queue item in one statement. A competing
// cancellation or approval can never leave an accepted action without a job.
const approveBatch$ = command(
  async ({ set }, row: ActionRow, signal: AbortSignal) => {
    const input = {
      authorizedConnectionId: row.dialog.driveUpload?.memberConnectionId,
    };
    const checkpoint: DriveProgress = { revision: 1, files: {} };
    const { rowCount } = await set(writeDb$).execute(sql`
    WITH accepted AS (
      UPDATE ${actions} SET opened_at=statement_timestamp()
      WHERE ${ownerCondition(row, row.id)} AND action_type='drive.upload' AND schema_version=1
      AND outcome IS NULL AND opened_at IS NULL AND expires_at>statement_timestamp()
      AND EXISTS (${sourceQuery(row)}) RETURNING id,org_id,user_id
    )
    INSERT INTO ${jobs} (id,kind,handler_version,org_id,user_id,input,checkpoint)
    SELECT id,${driveJob.kind},${driveJob.handlerVersion},org_id,user_id,
      ${JSON.stringify(input)}::jsonb,${JSON.stringify(checkpoint)}::jsonb FROM accepted
  `);
    signal.throwIfAborted();
    return rowCount === 1;
  },
);

function reviewTarget(
  progress: DriveProgress,
  decision: Review,
  grant: string | undefined,
) {
  if (decision.revision !== progress.revision) {
    return;
  }
  const review = progress.review;
  if (review?.approval) {
    if (
      !decision.authorizedConnectionId &&
      decision.answer?.requestId === review.approval.requestId
    ) {
      return review.fileId;
    }
    return;
  }
  if (review?.oauth) {
    if (
      !decision.answer &&
      grant &&
      decision.authorizedConnectionId === grant
    ) {
      return review.fileId;
    }
    return;
  }
  if (decision.answer || decision.authorizedConnectionId) {
    return;
  }
  return Object.keys(progress.files).find((id) => {
    return progress.files[id] === "failed";
  });
}

const resumeBatch$ = command(
  async (
    { set },
    row: ActionRow,
    progress: DriveProgress,
    { decision, grant }: { decision: Review; grant: string | undefined },
    signal: AbortSignal,
  ) => {
    const fileId = reviewTarget(progress, decision, grant);
    if (!fileId) {
      return false;
    }
    const checkpoint: DriveProgress = {
      revision: progress.revision + 1,
      files: { ...progress.files, [fileId]: "queued" },
    };
    const response = decision.answer
      ? { answer: decision.answer }
      : { authorizedConnectionId: decision.authorizedConnectionId };
    const changed = await set(writeDb$)
      .update(jobs)
      .set({
        status: "pending",
        checkpoint,
        input: sql`${jobs.input} || ${JSON.stringify(response)}::jsonb`,
        availableAt: backgroundJobDatabaseNow,
        updatedAt: backgroundJobDatabaseNow,
        completedAt: null,
      })
      .where(
        and(
          ownedJob(row),
          eq(jobs.status, "completed"),
          eq(jobs.checkpoint, progress),
          sql`EXISTS (SELECT 1 FROM ${actions} WHERE ${ownerCondition(row, row.id)}
      AND opened_at IS NOT NULL AND outcome IS NULL AND expires_at>statement_timestamp()
      AND EXISTS (${sourceQuery(row)}))`,
        ),
      );
    signal.throwIfAborted();
    return changed.rowCount === 1;
  },
);

export const submitDriveUpload$ = command(
  async (
    { get, set },
    current: { row: ActionRow; view: ChatActionView },
    decision: ChatActionDecision,
    signal: AbortSignal,
  ) => {
    const { row, view } = current;
    const { request, dialog } = view;
    const batch = dialog.driveUpload;
    if (
      get(organizationAuthContext$).tokenType !== "session" ||
      !row.chatThreadId ||
      request.actionType !== "drive.upload" ||
      !batch ||
      view.status !== "pending"
    ) {
      return false;
    }
    const account = await set(
      selectedDriveUploadAccount$,
      row,
      request.arguments.connectionId,
      row.chatThreadId,
      signal,
    );
    if (
      !account ||
      account.account !== batch.account ||
      account.email !== batch.email
    ) {
      return false;
    }
    const accepted =
      decision.choice === "approve" && !row.openedAt
        ? await set(approveBatch$, row, signal)
        : decision.choice === "drive.review" &&
          dialog.driveProgress &&
          (await set(
            resumeBatch$,
            row,
            dialog.driveProgress,
            { decision, grant: account.memberConnectionId },
            signal,
          ));
    if (!accepted) {
      return false;
    }
    if (hasChatLaunchTail()) {
      publishDriveUpload(row.id);
    }
    await set(notifyDriveUpload$, row, row.id);
    signal.throwIfAborted();
    return true;
  },
);
