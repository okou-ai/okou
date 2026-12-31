import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  type Review,
  answerDriveReview$,
  authorizeDriveReview$,
  driveReview$,
} from "../../signals/chat-page/drive-review.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { GoogleApprovalActions } from "./google-approval.tsx";
import { ProviderMessage } from "./provider-approval-summary.tsx";

export function DriveReviewDialog() {
  const review = useGet(driveReview$);
  return review ? <DriveReview key={review.id} review={review} /> : null;
}

function DriveReview({ review }: { readonly review: Review }) {
  const answer = useSet(answerDriveReview$);
  const [operation, authorize] = useLoadableSet(authorizeDriveReview$);
  const { t } = useTranslation();
  const signal = useViewSignal();
  const connecting = operation.state === "loading";
  const email = review.kind === "google" ? review.approval.email : review.email;
  const title =
    review.kind === "authorize"
      ? review.account.intent === "reconnect"
        ? t(($) => {
            return $.artifacts.googleDrive.reconnect;
          })
        : t(($) => {
            return $.artifacts.googleDrive.connect;
          })
      : t(($) => {
          return review.kind === "google" &&
            review.approval.toolName === "download_file_content"
            ? $.chat.attachments.googleDrivePicker.action
            : $.artifacts.googleDrive.upload;
        });
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          answer(review, null, connecting);
        }
      }}
    >
      <DialogContent maxWidth="sm" aria-describedby={undefined}>
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
        </DialogHeader>
        <div className="space-y-1 text-sm wrap-anywhere">
          {review.filename && <p className="font-medium">{review.filename}</p>}
          {email && <p className="text-muted-foreground">{email}</p>}
        </div>
        {review.kind === "google" ? (
          <>
            <ProviderMessage
              provider={{ account: email, title }}
              message={review.approval.payload.message}
              description={review.choices.description}
            />
            <DialogFooter>
              <GoogleApprovalActions
                choices={review.choices}
                action={{
                  source: "google-workspace-drive-mcp",
                  toolName: review.approval.toolName,
                }}
                busy={false}
                choose={(value) => {
                  return answer(review, value);
                }}
              />
            </DialogFooter>
          </>
        ) : (
          <>
            <p className="text-sm text-muted-foreground">
              {review.filename
                ? t(($) => {
                    return $.artifacts.googleDrive.largeFileAccess;
                  })
                : t(($) => {
                    return $.artifacts.googleDrive.pickerAccess;
                  })}
            </p>
            {review.kind === "authorize" && operation.state === "hasError" && (
              <p role="alert" className="text-sm text-destructive">
                {String(operation.error)}
              </p>
            )}
            <DialogFooter>
              <Button
                disabled={connecting}
                onClick={() => {
                  if (review.kind === "confirm") {
                    answer(review, review.connectionId);
                  } else {
                    detach(
                      authorize(review, signal),
                      Reason.DomCallback,
                      "connect Google Drive",
                    );
                  }
                }}
              >
                {title}
              </Button>
            </DialogFooter>
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}
