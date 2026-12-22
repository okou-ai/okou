import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { GmailReview } from "../../signals/chat-page/gmail-reviewed-send.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  PermissionCard,
  ProviderReviewDialog,
} from "./components/permission-card.tsx";
import { connectorCatalogIcon } from "./components/settings/connector-icons.tsx";
import { GoogleApprovalButtons, workspaceChoices } from "./google-approval.tsx";
import { ProviderApprovalSummary } from "./provider-approval-summary.tsx";

export function GmailSendReview({
  review$,
}: {
  readonly review$: Computed<GmailReview | null>;
}) {
  const { t } = useTranslation();
  const review = useGet(review$);
  if (!review) {
    return null;
  }
  const { approval, draft, choose } = review;
  const choices = workspaceChoices(approval.payload);
  if (!choices) {
    return null;
  }
  const name = t(($) => {
    return $.chat.elicitation.gmail.name;
  });
  const icon = connectorCatalogIcon("google-gmail-mcp");
  return (
    <div
      className="@container w-full min-w-0 shrink-0 px-4 py-3"
      key={approval.requestId}
    >
      <PermissionCard
        testId="gmail-send-review"
        busy={false}
        icon={icon}
        connectorName={name}
        description={draft.subject || choices.title}
        detail={
          <p className="truncate text-xs leading-5 text-muted-foreground">
            {draft.from}
          </p>
        }
      >
        {/* Send already started the review. Closing it leaves the pending choice untouched. */}
        <ProviderReviewDialog defaultOpen>
          <ProviderApprovalSummary
            provider={{ name, icon, account: draft.from, title: choices.title }}
            message={approval.payload.message}
          >
            <div className="space-y-1 rounded-lg bg-muted/40 p-3 text-sm">
              <p className="font-medium">{draft.subject}</p>
              <p className="text-muted-foreground">
                {t(
                  ($) => {
                    return $.chat.mail.recipientsLine;
                  },
                  { recipients: draft.to.join(", ") || "—" },
                )}
                {draft.cc.length > 0 && (
                  <>
                    {" "}
                    ·{" "}
                    {t(($) => {
                      return $.chat.mail.cc;
                    })}{" "}
                    {draft.cc.join(", ")}
                  </>
                )}
                {draft.bcc.length > 0 && (
                  <>
                    {" "}
                    ·{" "}
                    {t(($) => {
                      return $.chat.mail.bcc;
                    })}{" "}
                    {draft.bcc.join(", ")}
                  </>
                )}
              </p>
            </div>
          </ProviderApprovalSummary>
          {choices.description && (
            <p className="text-sm text-muted-foreground wrap-anywhere">
              {choices.description}
            </p>
          )}
          <GoogleApprovalButtons
            choices={choices}
            choose={(choice) => {
              detach(choose(choice), Reason.DomCallback);
            }}
            busy={false}
          />
        </ProviderReviewDialog>
      </PermissionCard>
    </div>
  );
}
