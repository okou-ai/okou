import type { McpElicitationOption } from "@okouai/api-contracts/validators/mcp-elicitation";
import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import type { GmailReview } from "../../signals/chat-page/gmail-reviewed-send.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  GoogleApprovalButtons,
  type GoogleChoiceProps,
  workspaceChoices,
} from "./google-approval.tsx";

// A send review can also ask to read the draft. Translate only the standard
// send question and known value/label pairs, leaving custom policy text intact.
function sendReviewChoices(
  choices: GoogleChoiceProps["choices"],
  t: TFunction<"common">,
) {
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
  const choices = workspaceChoices(approval.payload);
  if (!choices) {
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
          choices={sendReviewChoices(choices, t)}
          choose={(choice) => {
            detach(choose(choice), Reason.DomCallback);
          }}
          busy={false}
        />
      </div>
    </div>
  );
}
