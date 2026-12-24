import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button } from "@okouai/ui";
import { Check } from "lucide-react";
import { useTranslation } from "react-i18next";
import { GMAIL_LABEL_NOT_FOUND_ERROR_CODE } from "@okouai/api-contracts/validators/workflows";
import { GMAIL_MAILBOX_REQUIRED } from "@okouai/api-contracts/validators/gmail-trigger";
import type { GmailAutomationEventConfig } from "@okouai/api-contracts/contracts/workflows";
import type { GmailTriggerSignals } from "../../signals/chat-page/gmail-trigger.ts";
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
    <ChatCard className="flex h-[240px] w-full min-w-0 flex-col gap-3 p-4 text-left @[520px]:h-[178px]">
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
        <GmailTriggerHeader
          workflowName={summary.workflowName}
          eventConfig={summary.eventConfig}
        />
      )}
      {summary?.mailbox && (
        <bdi className="overflow-auto text-sm text-muted-foreground">
          {summary.mailbox}
        </bdi>
      )}
      <div
        role="status"
        className={
          summary
            ? "mt-auto flex items-center gap-2 text-sm"
            : "flex h-full items-center justify-center gap-2 text-sm"
        }
      >
        <Check size={16} aria-hidden="true" />
        {t(($) => {
          return $.chat.gmailTrigger.created;
        })}
        {receipt && receipt !== "sent" ? receiptLabel : null}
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
  const created = useGet(signals.created$) || review?.created;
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
  const { eventConfig, workflowName, mailboxes } = review;
  const { mailbox, connect, reconnect, selection, blocked } = mailboxChoice(
    review,
    selected,
    false,
  );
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
    return t(($) => {
      return eventConfig.event === "label_applied"
        ? $.workflows.automations.gmail.addLabelDescription
        : $.workflows.automations.gmail.addMessageDescription;
    });
  };
  return (
    <>
      <GmailTriggerHeader
        eventConfig={eventConfig}
        workflowName={workflowName}
      />
      <div
        className="min-h-0 flex-1 overflow-auto text-sm text-muted-foreground"
        role="status"
      >
        {message()}
      </div>
      <div className="flex min-w-0 flex-col gap-2 @[520px]:flex-row @[520px]:items-center @[520px]:justify-between">
        <div className="min-w-0 flex-1 text-sm">
          <GmailTriggerInbox
            mailboxes={mailboxes}
            email={mailbox?.email ?? review.mailbox}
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
  eventConfig,
  workflowName,
}: {
  readonly eventConfig: GmailAutomationEventConfig;
  readonly workflowName: string;
}) {
  const { t } = useTranslation();
  const rule =
    eventConfig.event === "new_message"
      ? formatGmailMatchSummary(eventConfig, true)
      : t(
          ($) => {
            return $.workflows.automations.gmail.labelAppliedRule;
          },
          { label: eventConfig.labelName },
        );
  return (
    <div className="flex items-center gap-3">
      <div className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/50 bg-background">
        <ConnectorIcon icon={connectorCatalogIcon("gmail")} size={23} />
      </div>
      <div className="min-w-0 text-sm">
        <div className="truncate font-medium" title={workflowName}>
          {workflowName}
        </div>
        <div className="max-h-10 overflow-auto wrap-anywhere text-muted-foreground">
          {rule}
        </div>
      </div>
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
  const select = useSet(signals.selectedId$);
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
      disabled={busy}
      onValueChange={(id) => {
        select(id);
      }}
    />
  ) : (
    <bdi className="block overflow-auto whitespace-nowrap">{email}</bdi>
  );
}
