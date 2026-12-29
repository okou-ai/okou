import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, DialogClose, Skeleton } from "@okouai/ui";
import type { ReactNode } from "react";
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
import { ChatCardDetails } from "./components/chat-card-details.tsx";
import {
  PermissionCard,
  PermissionResult,
} from "./components/permission-card.tsx";
import { connectorCatalogIcon } from "./components/settings/connector-icons.tsx";
import { useCardReceiptLabel } from "./use-card-receipt.ts";

export function GmailTriggerCard({
  signals,
}: {
  readonly signals: GmailTriggerSignals;
}) {
  const { t } = useTranslation();
  const watch = useGmailTrigger(signals);
  const { summary, followup, problem, choices, complete, created } = watch;
  const rule = useGmailRule(summary, watch.inbox);
  const inbox = choices ? undefined : watch.inbox;
  const configured = t(($) => {
    return $.chat.gmailTrigger.created;
  });
  const details = summary && (
    <>
      <p className="font-medium text-foreground">
        {t(
          ($) => {
            return $.chat.gmailTrigger.runOnMatch;
          },
          { workflow: summary.workflowName },
        )}
      </p>
      {summary.workflowDescription && <p>{summary.workflowDescription}</p>}
      {inbox && (
        <p>
          {t(($) => {
            return $.chat.gmailTrigger.inbox;
          })}{" "}
          <bdi>{inbox}</bdi>
        </p>
      )}
      <p className="whitespace-pre-wrap">{rule}</p>
      {watch.authorize && <p>{watch.authorize}</p>}
      {problem && <p className="text-destructive">{problem}</p>}
    </>
  );

  return (
    <PermissionCard
      testId="gmail-trigger-card"
      busy={watch.busy || watch.loading}
      icon={connectorCatalogIcon("gmail")}
      question={
        summary?.workflowName ??
        t(($) => {
          return $.chat.gmailTrigger.title;
        })
      }
      description={
        followup ??
        (created && !complete ? (
          configured
        ) : (
          <span className="flex gap-1">
            {inbox && (
              <span className="hidden min-w-0 gap-1 @[640px]:flex">
                <bdi className="truncate">{inbox}</bdi>
                <span>·</span>
              </span>
            )}
            <bdi className="truncate">{rule.replaceAll("\n", " · ")}</bdi>
          </span>
        ))
      }
      error={problem}
      details={details}
    >
      {inbox && (
        <bdi className="mr-auto min-w-0 truncate text-sm text-muted-foreground @[640px]:hidden">
          {inbox}
        </bdi>
      )}
      {complete ? (
        <PermissionResult allowed>{configured}</PermissionResult>
      ) : (
        <GmailTriggerAction watch={watch} details={details} />
      )}
    </PermissionCard>
  );
}

function GmailTriggerAction({
  watch,
  details,
}: {
  readonly watch: ReturnType<typeof useGmailTrigger>;
  readonly details: ReactNode;
}) {
  const { t } = useTranslation();
  const { summary, created, busy, choices } = watch;
  if (watch.loading) {
    return <Skeleton className="h-9 w-24" />;
  }
  if (!summary) {
    return (
      <Button
        type="button"
        variant="neutral"
        onClick={() => {
          watch.retry();
        }}
      >
        {t(($) => {
          return $.chat.workspace.retry;
        })}
      </Button>
    );
  }
  const confirm = (
    <Button
      type="button"
      className="shrink-0 px-3"
      pending={busy}
      disabled={busy || (!created && !watch.hasSelection)}
      onClick={watch.confirm}
    >
      {t(($) => {
        return created
          ? $.chat.actions.continue
          : watch.authorize
            ? $.chat.gmailTrigger.authorize
            : $.chat.gmailTrigger.create;
      })}
    </Button>
  );
  if (!choices) {
    return confirm;
  }
  const question = t(($) => {
    return $.workflows.automations.gmail.mailbox;
  });
  return (
    <ChatCardDetails
      label={t(($) => {
        return $.chat.gmailTrigger.chooseInbox;
      })}
      title={question}
    >
      {details}
      <WorkflowSelect
        items={[
          { value: "", label: question, disabled: true },
          ...choices.map((item) => {
            return { value: item.id, label: item.email };
          }),
        ]}
        value={watch.selected ?? ""}
        ariaLabel={question}
        wrapLabels
        triggerClassName="h-auto min-h-9 w-full py-1"
        disabled={busy}
        onValueChange={(id) => {
          watch.select(id);
        }}
      />
      <div className="flex justify-end gap-2">
        <DialogClose render={<Button variant="neutral" />}>
          {t(($) => {
            return $.chat.actions.cancel;
          })}
        </DialogClose>
        {confirm}
      </div>
    </ChatCardDetails>
  );
}

function useGmailTrigger(signals: GmailTriggerSignals) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const load = useLoadable(signals.review$);
  const review = load.state === "hasData" ? load.data : null;
  const installed = useGet(signals.created$);
  const receipt = useGet(signals.receipt$);
  const followup = useCardReceiptLabel(receipt === "sent" ? null : receipt);
  const submitted = useGet(signals.sent$);
  const busy = useGet(signals.busy$);
  const selected = useGet(signals.selectedId$);
  const [operation, submit] = useLoadableSet(signals.submit$);

  // A historical receipt has no review. A live one keeps the reviewed rule
  // and the mailbox confirmed by the server, even if a different tab answered.
  const complete = !!receipt || submitted;
  const created = complete || !!installed || !!review?.created;
  const summary = installed ?? review;
  const loading = !complete && load.state === "loading";
  const { mailbox, connect, reconnect, selection, blocked } = mailboxChoice(
    review,
    selected,
    false,
  );
  const inbox = summary?.mailbox ?? (created ? undefined : mailbox?.email);
  const choices =
    !created && review && review.mailboxes.length > 1 ? review.mailboxes : null;
  const error = operation.state === "hasData" ? operation.data : null;
  const failure = () => {
    if (created || loading) {
      return null;
    }
    if (!review) {
      return t(($) => {
        return $.chat.gmailTrigger.unavailable;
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
    return null;
  };
  const auth = !created && (connect || reconnect);
  return {
    summary,
    complete,
    created,
    loading,
    busy,
    followup,
    choices,
    selected,
    select: useSet(signals.selectMailbox$),
    retry: useSet(signals.retry$),
    inbox,
    problem: failure(),
    authorize:
      auth &&
      t(($) => {
        return reconnect
          ? $.workflows.automations.gmail.reconnect
          : $.workflows.automations.gmail.connect;
      }),
    hasSelection: !!selection,
    confirm: () => {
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
    },
  };
}

function useGmailRule(summary: GmailTriggerSummary | null, inbox?: string) {
  const { t } = useTranslation();
  if (!summary) {
    return t(($) => {
      return $.chat.gmailTrigger.description;
    });
  }
  const { eventConfig } = summary;
  return eventConfig.event === "new_message"
    ? formatGmailMatchSummary(eventConfig, true, { inbox })
    : t(
        ($) => {
          return $.workflows.automations.gmail.labelAppliedRule;
        },
        { label: eventConfig.labelName },
      );
}
