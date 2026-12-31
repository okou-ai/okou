import { command } from "ccstate";
import { and, eq, gt, isNull, sql } from "drizzle-orm";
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
import { nowDate } from "../../lib/time";
import { publishChatThreadDetailChangedSafely$ } from "../external/realtime";
import { writeDb$ } from "../external/db";
import { organizationAuthContext$ } from "../auth/auth-context";
import { settle } from "../utils";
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
  type DriveSaveResponse,
  snapshotDriveFile$,
  syncArtifactToGoogleDrive$,
} from "./google-drive-artifact-sync.service";
import { uploadFingerprint } from "./google-drive-review.service";
import { DRIVE_MCP, workspaceMcpOnly } from "./google-workspace-access";

type Request = Extract<ChatAction, { actionType: "drive.upload" }>;
type Upload = Extract<ChatActionDecision, { choice: "upload" }>;

export const driveUploadEnabled$ = command(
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

const selectedAccount$ = command(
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
      selectedAccount$,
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
      actions: [{ id: "deny" }],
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

export function driveProgress(row: ActionRow): DriveProgress | undefined {
  return row.result && "drive" in row.result
    ? driveProgressSchema.parse(row.result.drive)
    : undefined;
}

function canSubmit(progress: DriveProgress, decision: Upload) {
  if (
    progress.revision !== decision.revision ||
    Object.values(progress.files).some((status) => {
      return (
        status === "uploading" ||
        status === "refused" ||
        status === "unconfirmed"
      );
    })
  ) {
    return false;
  }
  const previous = progress.files[decision.fileId];
  const prompt = progress.review;
  if (prompt) {
    if (prompt.fileId !== decision.fileId || previous !== "review") {
      return false;
    }
    return prompt.approval
      ? decision.answer?.requestId === prompt.approval.requestId
      : !!prompt.oauth && !decision.answer && !!decision.authorizedConnectionId;
  }
  return !decision.answer && (!previous || previous === "failed");
}

function checkFile(row: ActionRow, view: ChatActionView, decision: Upload) {
  const { request, dialog } = view;
  const batch = dialog.driveUpload;
  const file = batch?.files.find((item) => {
    return item.id === decision.fileId;
  });
  const threadId = row.chatThreadId;
  if (
    request.actionType !== "drive.upload" ||
    !threadId ||
    row.resumeOn !== "never" ||
    (view.status !== "pending" && view.status !== "approved") ||
    !batch ||
    !file ||
    (!file.resumable && decision.authorizedConnectionId)
  ) {
    return;
  }
  const prior =
    view.status === "pending" ? { revision: 0, files: {} } : view.driveProgress;
  if (!prior || !canSubmit(prior, decision)) {
    return;
  }

  const { connectionId, folderId } = request.arguments;

  return { file, batch, threadId, prior, connectionId, folderId };
}

function recordResult(
  claim: DriveProgress,
  fileId: string,
  response: DriveSaveResponse | undefined,
) {
  const progress: DriveProgress = {
    revision: claim.revision,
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

// Persist the claim before any provider call. A lost response leaves an
// occupied slot. A second tab, refresh or stale click cannot replay that PUT.
export const saveReviewedDriveFile$ = command(
  async (
    { get, set },
    current: { row: ActionRow; view: ChatActionView },
    decision: Upload,
    signal: AbortSignal,
  ): Promise<ChatActionView | undefined> => {
    const { row, view } = current;
    if (get(organizationAuthContext$).tokenType !== "session") {
      return;
    }
    const checked = checkFile(row, view, decision);
    if (!checked) {
      return;
    }
    const { file, batch, threadId, prior, connectionId, folderId } = checked;
    const account = await set(
      selectedAccount$,
      row,
      connectionId,
      threadId,
      signal,
    );
    if (
      !account ||
      account.account !== batch.account ||
      account.email !== batch.email
    ) {
      return;
    }
    const claim: DriveProgress = {
      revision: prior.revision + 1,
      files: { ...prior.files, [file.id]: "uploading" },
    };
    const [claimed] = await set(writeDb$)
      .update(actions)
      .set({
        outcome: "approved",
        resolvedAt: row.resolvedAt ?? nowDate(),
        result: { drive: claim },
      })
      .where(
        and(
          ownerCondition(row, row.id),
          eq(actions.actionType, "drive.upload"),
          gt(actions.expiresAt, nowDate()),
          sql`EXISTS (${sourceQuery(row)})`,
          row.result
            ? and(
                eq(actions.outcome, "approved"),
                eq(actions.result, row.result),
              )
            : isNull(actions.outcome),
        ),
      )
      .returning({ id: actions.id });
    signal.throwIfAborted();
    if (!claimed) {
      return;
    }

    const result = await settle(
      set(
        syncArtifactToGoogleDrive$,
        {
          orgId: row.orgId,
          userId: row.userId,
          chatThreadId: threadId,
          connectionId,
          artifactId: file.id,
          mode: "original",
          answer: decision.answer,
          authorizedConnectionId: decision.authorizedConnectionId,
          batch: {
            folderId,
            actionId: row.id,
            revision: file.revision,
            subject: account.subject,
          },
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    const progress = recordResult(
      claim,
      file.id,
      result.ok ? result.value : undefined,
    );
    const status = batch.files.every((item) => {
      return progress.files[item.id] === "uploaded";
    })
      ? "completed"
      : "approved";
    const [saved] = await set(writeDb$)
      .update(actions)
      .set({ outcome: status, result: { drive: progress } })
      .where(
        and(
          ownerCondition(row, row.id),
          eq(actions.outcome, "approved"),
          eq(actions.result, { drive: claim }),
        ),
      )
      .returning({ id: actions.id });
    signal.throwIfAborted();
    if (!saved) {
      return;
    }
    if (status === "completed") {
      await set(
        publishChatThreadDetailChangedSafely$,
        { orgId: row.orgId, userId: row.userId },
        threadId,
      );
    }
    return {
      ...view,
      dialog: { ...view.dialog, actions: [] },
      status,
      driveProgress: progress,
    };
  },
);
