import { command } from "ccstate";
import type {
  ChatActionDecision,
  ChatActionView,
  DriveReviewContent,
} from "@okouai/api-contracts/validators/chat-actions";
import { requestDriveReview$ } from "./drive-review.ts";

type Review = Extract<ChatActionDecision, { choice: "respond" }>;

export function driveReply(content: DriveReviewContent): Review {
  return { choice: "respond", answer: { action: "accept", content } };
}

// The server owns the batch and any paused file. Confirm only the selection
// or provider challenge the member actually saw.
export const prepareDriveReview$ = command(
  async (
    { set },
    view: ChatActionView,
    decision: Review,
    signal: AbortSignal,
  ): Promise<Review | undefined> => {
    const {
      driveProgress: progress,
      driveUpload: batch,
      actions,
    } = view.dialog;
    const revision = progress?.revision ?? 0;
    if (
      !batch ||
      decision.answer.action !== "accept" ||
      revision !== decision.answer.content.revision ||
      !actions.some((action) => {
        return action.id === "respond";
      })
    ) {
      return;
    }
    const review = progress?.review;
    if (!review) {
      return driveReply({ revision });
    }
    const filename = batch.files.find((file) => {
      return file.id === review.fileId;
    })?.name;
    if (review.approval) {
      const choice = await set(
        requestDriveReview$,
        { approval: review.approval, filename },
        signal,
      );
      signal.throwIfAborted();
      if (choice) {
        return driveReply({
          revision,
          requestId: review.approval.requestId,
          choice,
        });
      }
    } else if (review.oauth) {
      const consent = await set(
        requestDriveReview$,
        { oauth: review.oauth, filename },
        signal,
      );
      signal.throwIfAborted();
      if (consent) {
        return driveReply({ revision, authorizedConnectionId: consent });
      }
    }
    return;
  },
);
