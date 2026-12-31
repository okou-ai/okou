import { command } from "ccstate";
import type {
  ChatActionDecision,
  ChatActionView,
} from "@okouai/api-contracts/validators/chat-actions";
import { requestDriveReview$ } from "./drive-review.ts";

type Review = Extract<ChatActionDecision, { choice: "drive.review" }>;

// The server owns the batch and the paused file. A click can answer only
// the challenge the member actually saw, or retry a failed preparation.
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
    if (
      !batch ||
      !progress ||
      progress.revision !== decision.revision ||
      !actions.some((action) => {
        return action.id === "drive.review";
      })
    ) {
      return;
    }
    const review = progress.review;
    const body: Review = {
      choice: "drive.review",
      revision: progress.revision,
    };
    if (!review) {
      return body;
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
        return {
          ...body,
          answer: { requestId: review.approval.requestId, choice },
        };
      }
    } else if (review.oauth) {
      const consent = await set(
        requestDriveReview$,
        { oauth: review.oauth, filename },
        signal,
      );
      signal.throwIfAborted();
      if (consent) {
        return { ...body, authorizedConnectionId: consent };
      }
    }
    return;
  },
);
