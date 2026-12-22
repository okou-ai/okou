import type { WorkspaceApproval } from "../../signals/chat-page/workspace-approval.ts";
import type { McpElicitationOption } from "@okouai/api-contracts/validators/mcp-elicitation";
import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import type { GmailReview } from "../../signals/chat-page/gmail-reviewed-send.ts";
import {
  PermissionCard,
  ProviderReviewDialog,
} from "./components/permission-card.tsx";
import { connectorCatalogIcon } from "./components/settings/connector-icons.tsx";
import {
  approvalPrompt,
  ProviderApprovalSummary,
  ProviderDetails,
} from "./provider-approval-summary.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import { GoogleApprovalActions } from "./google-approval.tsx";

// A send review can also ask to read the draft. Translate only the standard
// send question and known value/label pairs, leaving custom policy text intact.
function sendReviewChoices(choices: WorkspaceApproval, t: TFunction<"common">) {
  if (
    !choices.title ||
    !/^Allow Okou to use send_message(?: for (?:this recipient|these recipients))?\?$/u.test(
      choices.title,
    )
  ) {
    return choices;
  }

  function localize(option: McpElicitationOption) {
    const { value, label } = option;
    if (value === "ALLOW_ONCE" && label === "Allow once") {
      return {
        value,
        label: t(($) => {
          return $.chat.elicitation.gmail.allowOnce;
        }),
      };
    }
    if (
      value === "ALLOW_AUDIENCE_ALWAYS" &&
      label === "Always allow for this recipient"
    ) {
      return {
        value,
        label: t(($) => {
          return $.chat.elicitation.gmail.allowRecipient;
        }),
      };
    }
    if (
      value === "ALLOW_AUDIENCE_ALWAYS" &&
      label === "Always allow for these recipients"
    ) {
      return {
        value,
        label: t(($) => {
          return $.chat.elicitation.gmail.allowRecipients;
        }),
      };
    }
    if (value === "ALLOW_TOOL_ALWAYS" && label === "Always allow this tool") {
      return {
        value,
        label: t(($) => {
          return $.chat.elicitation.gmail.allowAnyRecipient;
        }),
      };
    }
    if (value === "DENY_ONCE" && label === "Don't allow") {
      return {
        value,
        label: t(($) => {
          return $.chat.elicitation.gmail.denySend;
        }),
      };
    }
    return option;
  }

  return {
    ...choices,
    title: t(($) => {
      return $.chat.elicitation.gmail.sendEmail;
    }),
    allow: localize(choices.allow),
    persistent: choices.persistent.map(localize),
    deny: localize(choices.deny),
  };
}

interface VisibleDraft {
  readonly draft: GmailReview["draft"];
  readonly bodyText: string;
}

function normalizedText(text: string) {
  return text.replace(/\s+/gu, " ").trim();
}

// Gmail can return the draft itself as the approval message. Keep any extra
// instructions or differences visible, even when the draft is open above it.
function repeatsDraft(message: string, { draft, bodyText }: VisibleDraft) {
  if (
    bodyText !== draft.body &&
    normalizedText(bodyText) !== normalizedText(draft.body)
  ) {
    return false;
  }
  const preview = [
    `To: ${draft.to.join(", ")}`,
    draft.cc.length > 0 && `Cc: ${draft.cc.join(", ")}`,
    draft.bcc.length > 0 && `Bcc: ${draft.bcc.join(", ")}`,
    `Subject: ${draft.subject}`,
    `Body: ${draft.body}`,
  ]
    .filter(Boolean)
    .join(" ");
  return normalizedText(message) === normalizedText(preview);
}

function DraftRecipients({ draft }: { readonly draft: GmailReview["draft"] }) {
  const { t } = useTranslation();
  return (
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
  );
}

export function GmailSendReview({
  review$,
  visibleDraft,
}: {
  readonly review$: Computed<GmailReview | null>;
  readonly visibleDraft?: VisibleDraft;
}) {
  const { t } = useTranslation();
  const review = useGet(review$);
  if (!review) {
    return null;
  }
  const { approval, draft, choose } = review;
  const options = review.workspaceApproval;
  if (!options) {
    return null;
  }
  const compact =
    visibleDraft?.draft.provider === "gmail" &&
    draft.provider === "gmail" &&
    visibleDraft.draft.gmailMessageId === draft.gmailMessageId;
  const message =
    compact && repeatsDraft(approval.payload.message, visibleDraft)
      ? null
      : approval.payload.message;

  const choices = sendReviewChoices(options, t);
  const title = choices.title && approvalPrompt(choices.title);
  const actions = (
    <GoogleApprovalActions
      choices={choices}
      choose={(choice) => {
        detach(choose(choice), Reason.DomCallback);
      }}
      busy={false}
    />
  );
  if (compact) {
    return (
      <div
        className="@container w-full min-w-0 shrink-0 space-y-2 border-t border-border/60 px-4 py-3 text-sm wrap-anywhere"
        key={approval.requestId}
      >
        {title && <p className="font-medium">{title}</p>}
        {(message || choices.description) && (
          <ProviderDetails
            provider={{ gmail: true, account: draft.from, title }}
            message={message ?? ""}
            description={choices.description}
            showMessage
          />
        )}
        {actions}
      </div>
    );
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
        description={draft.subject || title}
        detail={
          <p className="truncate text-xs leading-5 text-muted-foreground">
            {draft.from}
          </p>
        }
      >
        {/* Send already started the review. Closing it leaves the pending choice untouched. */}
        <ProviderReviewDialog defaultOpen>
          <ProviderApprovalSummary
            provider={{
              gmail: true,
              name,
              icon,
              account: draft.from,
              title,
            }}
            message={approval.payload.message}
          >
            <DraftRecipients draft={draft} />
          </ProviderApprovalSummary>
          {choices.description && (
            <p className="text-sm text-muted-foreground wrap-anywhere">
              {approvalPrompt(choices.description)}
            </p>
          )}
          <div className="@container">{actions}</div>
        </ProviderReviewDialog>
      </PermissionCard>
    </div>
  );
}
