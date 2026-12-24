import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, cn } from "@okouai/ui";
import { Check } from "lucide-react";
import { useTranslation } from "react-i18next";
import { GMAIL_LABEL_NOT_FOUND_ERROR_CODE } from "@okouai/api-contracts/validators/workflows";
import { GMAIL_MAILBOX_REQUIRED } from "@okouai/api-contracts/validators/gmail-trigger";
import type {
  GmailTriggerSignals,
  GmailTriggerSummary,
} from "../../signals/chat-page/gmail-trigger.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { mailboxChoice } from "../workflows-page/gmail-trigger.tsx";
import {
  formatGmailMatchSummary,
  WorkflowSelect,
} from "../workflows-page/workflow-shared.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { useCardReceiptLabel } from "./use-card-receipt.ts";

export function GmailTriggerCard({
  signals,
}: {
  readonly signals: GmailTriggerSignals;
}) {
  const receipt = useGet(signals.receipt$);
  const submitted = useGet(signals.sent$);
  return (
    <ChatCard
      className={cn(
        "flex w-full min-w-0 flex-col justify-center gap-2 px-4 py-3 text-left text-sm",
        !signals.initiallyComplete && "h-56 @[400px]:h-48 @[520px]:h-[152px]",
      )}
    >
      {receipt || submitted ? (
        <GmailTriggerReceipt signals={signals} />
      ) : (
        <GmailTriggerContent signals={signals} />
      )}
    </ChatCard>
  );
}

function GmailTriggerReceipt({
  signals,
}: {
  readonly signals: GmailTriggerSignals;
}) {
  const { t } = useTranslation();
  const receipt = useGet(signals.receipt$);
  const receiptLabel = useCardReceiptLabel(receipt);
  const preview = useLoadable(signals.review$);
  const summary =
    useGet(signals.created$) ??
    (preview.state === "hasData" ? preview.data : null);
  return (
    <>
      {summary && (
        <GmailTriggerHeader summary={summary} inbox={summary.mailbox} />
      )}
      <div className="flex shrink-0 flex-col gap-2 @[520px]:flex-row @[520px]:items-center @[520px]:justify-between">
        {summary?.mailbox && <InboxAddress email={summary.mailbox} />}
        <div role="status" className="flex items-center gap-2">
          <Check size={16} className="shrink-0" aria-hidden="true" />
          {t(($) => {
            return $.chat.gmailTrigger.created;
          })}
          {receipt && receipt !== "sent" ? receiptLabel : null}
        </div>
      </div>
    </>
  );
}

function GmailTriggerUnavailable({
  signals,
}: {
  readonly signals: GmailTriggerSignals;
}) {
  const { t } = useTranslation();
  const retry = useSet(signals.retry$);
  return (
    <div className="flex h-full flex-col items-center justify-center gap-3 text-sm text-muted-foreground">
      {t(($) => {
        return $.workflows.automations.gmail.unavailable;
      })}
      <Button
        type="button"
        size="sm"
        variant="neutral"
        onClick={() => {
          retry();
        }}
      >
        {t(($) => {
          return $.chat.workspace.retry;
        })}
      </Button>
    </div>
  );
}

function GmailTriggerContent({
  signals,
}: {
  readonly signals: GmailTriggerSignals;
}) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const load = useLoadable(signals.review$);
  const review = load.state === "hasData" ? load.data : null;
  const installed = useGet(signals.created$);
  const created = !!installed || review?.created;
  const busy = useGet(signals.busy$);
  const selected = useGet(signals.selectedId$);
  const [operation, submit] = useLoadableSet(signals.submit$);
  if (load.state === "loading") {
    return (
      <div aria-busy="true" className="space-y-3">
        <div className="h-10 w-1/2 animate-pulse rounded-lg bg-muted" />
        <div className="h-5 w-3/4 animate-pulse rounded-lg bg-muted" />
      </div>
    );
  }
  if (!review) {
    return <GmailTriggerUnavailable signals={signals} />;
  }
  const { mailboxes } = review;
  const { mailbox, connect, reconnect, selection, blocked } = mailboxChoice(
    review,
    selected,
    false,
  );
  const inbox =
    installed?.mailbox ??
    review.mailbox ??
    (created ? undefined : mailbox?.email);
  const error = operation.state === "hasData" ? operation.data : null;
  const needsAuth = connect || reconnect;
  const message = () => {
    if (created) {
      return t(($) => {
        return $.chat.gmailTrigger.created;
      });
    }
    if (error === GMAIL_LABEL_NOT_FOUND_ERROR_CODE) {
      return t(($) => {
        return $.workflows.automations.gmail.labelNotFound;
      });
    }
    if (error === GMAIL_MAILBOX_REQUIRED) {
      return t(($) => {
        return $.chat.gmailTrigger.wrongMailbox;
      });
    }
    if (error || blocked || operation.state === "hasError") {
      return t(($) => {
        return $.workflows.automations.gmail.unavailable;
      });
    }
    if (reconnect) {
      return t(($) => {
        return $.workflows.automations.gmail.reconnect;
      });
    }
    if (connect) {
      return t(($) => {
        return $.workflows.automations.gmail.connect;
      });
    }
    return null;
  };
  return (
    <>
      <GmailTriggerHeader summary={review} inbox={inbox} notice={message()} />
      <div className="flex min-w-0 shrink-0 flex-col gap-2 @[520px]:flex-row @[520px]:items-center @[520px]:justify-between">
        <div className="min-w-0 flex-1 text-sm">
          <GmailTriggerInbox
            mailboxes={mailboxes}
            email={inbox}
            signals={signals}
            created={!!created}
          />
        </div>
        <Button
          type="button"
          pending={busy}
          disabled={busy || (!created && !selection)}
          onClick={() => {
            detach(
              submit(
                selection,
                t(($) => {
                  return $.chat.gmailTrigger.followup;
                }),
                page,
              ),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return created
              ? $.chat.actions.continue
              : needsAuth
                ? $.chat.gmailTrigger.authorize
                : $.chat.gmailTrigger.create;
          })}
        </Button>
      </div>
    </>
  );
}

function GmailTriggerHeader({
  summary: { eventConfig, workflowName, workflowDescription },
  inbox,
  notice,
}: {
  readonly summary: GmailTriggerSummary;
  readonly inbox?: string;
  readonly notice?: string | null;
}) {
  const { t } = useTranslation();
  const rule =
    eventConfig.event === "new_message"
      ? formatGmailMatchSummary(eventConfig, true, { inbox })
      : t(
          ($) => {
            return $.workflows.automations.gmail.labelAppliedRule;
          },
          { label: eventConfig.labelName },
        );
  return (
    <div className="flex min-h-0 items-start gap-3 overflow-y-auto">
      <div className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/50 bg-background">
        <ConnectorIcon icon={connectorCatalogIcon("gmail")} size={23} />
      </div>
      <div className="min-w-0 wrap-anywhere text-muted-foreground">
        {notice && <p role="status">{notice}</p>}
        <p className="font-medium text-foreground">
          {t(
            ($) => {
              return $.chat.gmailTrigger.runOnMatch;
            },
            { workflow: workflowName },
          )}
        </p>
        {workflowDescription && <p>{workflowDescription}</p>}
        <p className="whitespace-pre-wrap">{rule}</p>
      </div>
    </div>
  );
}

function InboxAddress({ email }: { readonly email: string }) {
  const { t } = useTranslation();
  return (
    <div className="min-w-0 max-h-10 overflow-auto wrap-anywhere">
      <span className="mr-2 text-muted-foreground">
        {t(($) => {
          return $.chat.gmailTrigger.inbox;
        })}
      </span>
      <bdi>{email}</bdi>
    </div>
  );
}

function GmailTriggerInbox({
  mailboxes,
  email,
  signals,
  created,
}: {
  readonly mailboxes: readonly { id: string; email: string }[];
  readonly email?: string;
  readonly signals: GmailTriggerSignals;
  readonly created: boolean;
}) {
  const { t } = useTranslation();
  const question = t(($) => {
    return $.workflows.automations.gmail.mailbox;
  });
  const selected = useGet(signals.selectedId$);
  const select = useSet(signals.selectMailbox$);
  const busy = useGet(signals.busy$);
  return mailboxes.length > 1 && !created ? (
    <WorkflowSelect
      items={[
        { value: "", label: question, disabled: true },
        ...mailboxes.map((item) => {
          return { value: item.id, label: item.email };
        }),
      ]}
      value={selected ?? ""}
      ariaLabel={question}
      wrapLabels
      triggerClassName="h-auto min-h-9 w-full py-1"
      disabled={busy}
      onValueChange={(id) => {
        select(id);
      }}
    />
  ) : email ? (
    <InboxAddress email={email} />
  ) : null;
}
