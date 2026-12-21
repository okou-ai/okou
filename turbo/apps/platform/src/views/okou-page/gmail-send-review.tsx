import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import type { GmailReview } from "../../signals/chat-page/gmail-reviewed-send.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { GoogleApprovalButtons, workspaceChoices } from "./google-approval.tsx";

export function GmailSendReview({
  review$,
  compact = false,
}: {
  readonly review$: Computed<GmailReview | null>;
  readonly compact?: boolean;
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
      <div className="max-h-40 overflow-y-auto whitespace-pre-wrap text-sm">
        {approval.payload.message}
        {choices.description && <p>{choices.description}</p>}
      </div>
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
