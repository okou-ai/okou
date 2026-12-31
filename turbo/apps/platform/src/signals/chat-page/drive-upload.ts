import { command } from "ccstate";
import type {
  ChatActionDecision,
  ChatActionView,
} from "@okouai/api-contracts/validators/chat-actions";
import { requestDriveReview$ } from "./drive-review.ts";

type Upload = Extract<ChatActionDecision, { choice: "upload" }>;

// Resolve missing large-file consent before writing any smaller originals.
// After a pause, finish the exact provider challenge before moving on.
export const nextDriveUpload$ = command(
  async (
    { set },
    view: ChatActionView,
    grant: string | undefined,
    signal: AbortSignal,
  ): Promise<Upload | undefined> => {
    const batch = view.dialog.driveUpload;
    const progress = view.driveProgress;
    const review = progress?.review;
    if (!batch || (view.status !== "pending" && view.status !== "approved")) {
      return;
    }
    const pending = batch.files.filter((file) => {
      const status = progress?.files[file.id];
      return !status || status === "failed";
    });
    const file = review
      ? batch.files.find((item) => {
          return item.id === review.fileId;
        })
      : (pending.find((item) => {
          return item.resumable;
        }) ?? pending[0]);
    if (!file) {
      return;
    }

    const decision: Upload = {
      choice: "upload",
      fileId: file.id,
      revision: progress?.revision ?? 0,
      ...(file.resumable && grant ? { authorizedConnectionId: grant } : {}),
    };
    if (review?.approval) {
      const choice = await set(
        requestDriveReview$,
        { approval: review.approval, filename: file.name },
        signal,
      );
      signal.throwIfAborted();
      if (!choice) {
        return;
      }
      decision.answer = { requestId: review.approval.requestId, choice };
    } else if (review?.oauth) {
      const consent = await set(
        requestDriveReview$,
        { oauth: review.oauth, filename: file.name },
        signal,
      );
      signal.throwIfAborted();
      if (!consent) {
        return;
      }
      decision.authorizedConnectionId = consent;
    }
    return decision;
  },
);
