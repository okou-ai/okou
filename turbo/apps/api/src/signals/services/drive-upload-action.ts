import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import type {
  ChatAction,
  ChatActionDecision,
  ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  driveProgressSchema,
  driveReviewContentSchema,
  type DriveReviewContent as Review,
  type DriveProgress,
} from "@okouai/api-contracts/validators/chat-actions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { backgroundJobs as jobs } from "@okouai/db/schema/background-job";
import { chatActionChangedEvent } from "@okouai/api-contracts/validators/realtime";
import type { ActionReview } from "./chat-actions";
import { backgroundJobDatabaseNow } from "./background-job.service";
import { hasChatLaunchTail, publishDriveUpload } from "../external/chat-launch";
import { publishMemberSignal$ } from "../external/realtime";
import { writeDb$ } from "../external/db";
import { tapError } from "../utils";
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
import {
  loadDriveMcpReadAccess$,
  snapshotDriveFile$,
} from "./google-drive-artifact-sync.service";
import { driveMcpFolderName } from "./google-drive-mcp.service";
import { uploadFingerprint } from "./google-drive-review.service";
import { DRIVE_MCP, workspaceMcpOnly } from "./google-workspace-access";

type Request = Extract<ChatAction, { actionType: "drive.upload" }>;
type Response = Extract<ChatActionDecision, { choice: "respond" }>;
function confirmedReview(response: Response) {
  if (response.token || response.answer.action !== "accept") {
    return;
  }
  return driveReviewContentSchema.safeParse(response.answer.content).data;
}
export const driveJob = {
  kind: "chat-drive-upload",
  handlerVersion: 1,
} as const;

const driveUploadContext$ = command(
  async ({ set }, owner: ActionOwner, signal: AbortSignal) => {
    const context = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    if (
      workspaceMcpOnly(context) &&
      isFeatureEnabled(FeatureSwitchKey.DriveUploadReview, context)
    ) {
      return context;
    }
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
    const resolution = resolveChatDriveAccount(
      rows,
      { threadId, connectionId },
      true,
    );
    if (
      resolution.type !== "resolved" ||
      (await set(driveActionDenied$, owner, "save", signal))
    ) {
      return;
    }
    const match = await set(matchingDriveOAuth$, owner, connectionId, signal);
    if (!match?.sourceSubject || !match.sourceEmail) {
      return;
    }
    return {
      resolution,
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
    threadId: string | null,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!threadId) {
      return;
    }
    const featureSwitchContext = await set(driveUploadContext$, owner, signal);
    if (!featureSwitchContext) {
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
    // Snapshot the optional label once. Reopening the card and reading job
    // progress must not fetch Drive metadata or change the approved destination.
    const { folderId } = args;
    let folderName: string | undefined;
    if (
      folderId !== "root" &&
      !(await set(driveActionDenied$, owner, "metadata", signal))
    ) {
      const access = await set(
        loadDriveMcpReadAccess$,
        { ...owner, featureSwitchContext, resolution: account.resolution },
        signal,
      );
      signal.throwIfAborted();
      if (
        access?.subject === account.subject &&
        access.email === account.email
      ) {
        folderName = await tapError(
          driveMcpFolderName(access.accessToken, folderId, signal),
        );
        signal.throwIfAborted();
      }
    }
    return {
      title: "Upload to Google Drive",
      description: account.email,
      // Generic clients cannot display this file manifest. With no generic
      // approve option, they open the original URL for the full review.
      actions: [{ id: "respond" }, { id: "deny" }],
      reviewRequired: true,
      details: [],
      driveUpload: {
        folderId,
        folderName,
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
    if (!issued.driveUpload || !(await set(driveUploadContext$, row, signal))) {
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
      actions: review ? [{ id: "respond" }] : [],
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
  if ("requestId" in decision) {
    return review?.approval?.requestId === decision.requestId
      ? review.fileId
      : undefined;
  }
  if (review?.oauth) {
    return grant && decision.authorizedConnectionId === grant
      ? review.fileId
      : undefined;
  }
  if (review || decision.authorizedConnectionId) {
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
    const response =
      "requestId" in decision
        ? { answer: { choice: decision.choice, requestId: decision.requestId } }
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
    current: { row: ActionRow; view: ActionReview },
    response: Response,
    signal: AbortSignal,
  ) => {
    const decision = confirmedReview(response);
    const { row, view } = current;
    const { dialog } = view;
    const batch = dialog.driveUpload;
    if (
      !decision ||
      get(organizationAuthContext$).tokenType !== "session" ||
      !row.chatThreadId ||
      row.actionType !== "drive.upload" ||
      !("connectionId" in row.arguments) ||
      !row.arguments.connectionId ||
      !batch ||
      view.status !== "pending"
    ) {
      return false;
    }
    const account = await set(
      selectedDriveUploadAccount$,
      row,
      row.arguments.connectionId,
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
    // Revision zero is the immutable selection presented to the member.
    // Only a later, matching checkpoint can accept an account or answer.
    const accepted = row.openedAt
      ? dialog.driveProgress &&
        (await set(
          resumeBatch$,
          row,
          dialog.driveProgress,
          { decision, grant: account.memberConnectionId },
          signal,
        ))
      : decision.revision === 0 &&
        !("requestId" in decision) &&
        !decision.authorizedConnectionId &&
        (await set(approveBatch$, row, signal));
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
