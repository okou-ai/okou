import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import type { GmailReview } from "../../signals/chat-page/gmail-reviewed-send.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { GoogleApprovalButtons, workspaceChoices } from "./google-approval.tsx";

// Gmail can return the draft itself as the approval message. Keep any extra
// instructions or differences visible, even when the draft is open above it.
function repeatsDraft(message: string, draft: GmailReview["draft"]) {
  const preview = [
    `To: ${draft.to.join(", ")}`,
    draft.cc.length > 0 && `Cc: ${draft.cc.join(", ")}`,
    draft.bcc.length > 0 && `Bcc: ${draft.bcc.join(", ")}`,
    `Subject: ${draft.subject}`,
    `Body: ${draft.body}`,
  ]
    .filter(Boolean)
    .join(" ");
  return (
    message.replace(/\s+/gu, " ").trim() ===
    preview.replace(/\s+/gu, " ").trim()
  );
}

export function GmailSendReview({
  review$,
  visibleDraft,
}: {
  readonly review$: Computed<GmailReview | null>;
  readonly visibleDraft?: GmailReview["draft"];
}) {
  const review = useGet(review$);
  if (!review) {
    return null;
  }
  const { approval, draft, choose } = review;
  const choices = workspaceChoices(approval.payload);
  if (!choices) {
    return null;
  }
  const compact =
    visibleDraft?.provider === "gmail" &&
    draft.provider === "gmail" &&
    visibleDraft.gmailMessageId === draft.gmailMessageId;
  const message =
    compact && repeatsDraft(approval.payload.message, visibleDraft)
      ? null
      : approval.payload.message;
  return (
    <div
      className="w-full min-w-0 shrink-0 space-y-2 border-t border-border/60 px-4 py-3 wrap-anywhere"
      key={approval.requestId}
    >
      {!compact && (
        <div className="text-sm font-medium">
          {draft.subject}
          <p className="text-xs text-muted-foreground">
            {draft.from} → {[...draft.to, ...draft.cc, ...draft.bcc].join(", ")}
          </p>
        </div>
      )}
      {(message || choices.description) && (
        <div className="max-h-40 overflow-y-auto whitespace-pre-wrap text-sm">
          {message}
          {choices.description && <p>{choices.description}</p>}
        </div>
      )}
      <div className="flex min-h-8 flex-wrap items-center gap-2">
        <GoogleApprovalButtons
          choices={choices}
          choose={(choice) => {
            detach(choose(choice), Reason.DomCallback);
          }}
          busy={false}
        />
      </div>
    </div>
  );
}
