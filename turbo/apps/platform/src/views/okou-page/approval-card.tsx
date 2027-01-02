import { DriveUploadCard } from "./drive-upload-card.tsx";
import { ApprovalGroups } from "./approval-groups.tsx";
import { MailDraftCard } from "./mail-draft-card.tsx";
import { MailDraftBatchCard } from "./mail-draft-batch-card.tsx";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import type {
  ChatActionDecision,
  ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  Badge,
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  useGet,
  useSet,
  useLoadable,
  useLoadableState,
  useLastLoadable,
} from "ccstate-react";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import {
  CircleCheck,
  CircleX,
  Clock,
  Hourglass,
  Link2,
  ShieldCheck,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatActionSignals } from "../../signals/chat-page/chat-action.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { AllowDurationButton } from "./components/allow-duration.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardSkeleton,
} from "./components/chat-action-card.tsx";

function ConnectorConfirmationIcon({
  signals,
}: {
  signals: ChatActionSignals;
}) {
  const icon = useLoadable(signals.icon$);
  if (icon.state === "loading") {
    return <ConnectorIcon icon={undefined} size={22} />;
  }
  if (icon.state === "hasError" || !icon.data) {
    return <Link2 size={22} aria-hidden />;
  }
  return typeof icon.data === "string" ? (
    <span className="relative inline-flex shrink-0 [&:has(img[hidden])>svg]:block">
      <ConnectorIcon icon={connectorCatalogIcon(icon.data)} size={22} />
      <Link2 className="absolute inset-0 hidden" size={22} aria-hidden />
    </span>
  ) : (
    <CustomConnectorIcon
      id={icon.data.id}
      iconDataUrl={icon.data.iconDataUrl}
      displayName={icon.data.displayName}
      size={22}
    />
  );
}

function needsReviewLink(state: ReturnType<typeof useApproval>) {
  const { view, handoff } = state;
  return (
    view?.status === "pending" &&
    !state.approve &&
    !handoff &&
    view.request.actionType !== "connector.authorize"
  );
}

function pendingAuthorization(view: ChatActionView | null) {
  if (
    view?.status !== "pending" ||
    view.request.actionType !== "connector.authorize"
  ) {
    return;
  }
  const service = view.dialog.details[0];
  return { suffix: service ? " · " + service : "" };
}

function ApprovalDialogFooter({
  signals,
  state,
}: {
  readonly signals: ChatActionSignals;
  readonly state: ReturnType<typeof useApproval>;
}) {
  const { t } = useTranslation();
  const { pending, handoff, canDeny, allow, decide, view } = state;
  const external = needsReviewLink(state);
  if (!canDeny && !allow && !handoff && !external) {
    return null;
  }
  return (
    <DialogFooter className="sticky -bottom-6 -mx-6 -mb-6 border-t border-border bg-card px-6 py-4">
      {canDeny && (
        <Button
          variant="neutral"
          disabled={pending}
          onClick={() => {
            return decide({ choice: "deny" });
          }}
        >
          {t(($) => {
            return $.chat.approval.deny;
          })}
        </Button>
      )}
      {allow}
      {handoff && (
        <Button
          disabled={pending}
          onClick={() => {
            return decide({ choice: "open" });
          }}
        >
          {t(($) => {
            return view?.request.actionType === "channel.connect"
              ? $.chat.approval.settings
              : $.chat.approval.linkReview;
          })}
        </Button>
      )}
      {external && <ReviewLink signals={signals} />}
    </DialogFooter>
  );
}

export function ApprovalCard({
  signals,
  occurrence = signals,
}: {
  readonly occurrence?: object;
  readonly signals: ChatActionSignals;
}) {
  // Copies share the decision, but only the initiating card owns the modal.
  const open = useGet(signals.details$) === occurrence;
  const state = useApproval(signals, occurrence);
  const { pending, description, error, decide, view } = state;
  const mail = useGet(signals.mail$);
  const isMailReview =
    Boolean(signals.threadId) &&
    view?.status === "pending" &&
    view.request.actionType === "email.review";
  const loading = state.loading || (isMailReview && !mail);
  const drive = view?.dialog.driveUpload;
  return (
    <div className="@container w-full">
      <ChatActionCard
        data-testid="chat-action-card"
        aria-busy={loading || undefined}
      >
        {loading ? (
          <ChatActionCardSkeleton />
        ) : isMailReview && mail ? (
          "draft" in mail ? (
            <MailDraftCard signals={mail.draft} />
          ) : (
            <MailDraftBatchCard signals={mail.batch} />
          )
        ) : drive && view ? (
          <DriveUploadCard
            standalone={!signals.threadId}
            view={view}
            batch={drive}
            open={open}
            show={state.show}
            decide={decide}
            description={description}
            error={error}
            pending={pending}
          />
        ) : (
          <ApprovalSummary signals={signals} state={state} />
        )}
      </ChatActionCard>
      {!drive && (
        <Dialog open={open} onOpenChange={state.show}>
          <DialogContent maxWidth="md">
            <ApprovalDetails state={state} />
            {error && (
              <p role="alert" className="text-sm text-destructive">
                {error}
              </p>
            )}
            <ApprovalDialogFooter signals={signals} state={state} />
          </DialogContent>
        </Dialog>
      )}
    </div>
  );
}

function ApprovalSummary({
  signals,
  state,
}: {
  readonly signals: ChatActionSignals;
  readonly state: ReturnType<typeof useApproval>;
}) {
  const { t } = useTranslation();
  const { view, title, description, error, icon: StatusIcon } = state;
  const oauth = pendingAuthorization(view);
  return (
    <ChatActionCardBody
      icon={
        oauth ? (
          <ConnectorConfirmationIcon signals={signals} />
        ) : (
          <StatusIcon aria-hidden size={22} />
        )
      }
      title={
        oauth
          ? t(($) => {
              return $.chat.connectorConfirmation.title;
            }) + oauth.suffix
          : title
      }
      description={
        oauth
          ? t(($) => {
              return $.chat.connectorConfirmation.description;
            })
          : description
      }
      error={error}
    >
      <ApprovalControls signals={signals} state={state} />
    </ChatActionCardBody>
  );
}

function ApprovalDetails({ state }: { state: ReturnType<typeof useApproval> }) {
  const { title, description, dialog, icon: StatusIcon } = state;
  const permissions = useLoadable(state.permissions$);
  const { catalog, summary } =
    permissions.state === "hasData" && permissions.data ? permissions.data : {};
  return (
    <div className="min-w-0 space-y-4">
      <DialogHeader className="pr-6 text-left">
        <DialogTitle className="wrap-anywhere">
          {summary?.label ?? title}
        </DialogTitle>
        {summary && (
          <div className="text-sm wrap-anywhere">
            <p>{summary.description}</p>
            <p className="mt-1 text-xs text-muted-foreground">{title}</p>
          </div>
        )}
        {state.decision && (
          <div className="flex flex-wrap gap-2 text-xs font-medium">
            <Badge>
              <StatusIcon
                aria-hidden
                className={state.positive ? "text-green-600" : undefined}
              />
              {state.decision}
            </Badge>
            {state.queued && (
              <Badge className="text-muted-foreground">
                <Clock aria-hidden />
                {state.queued}
              </Badge>
            )}
          </div>
        )}
        <DialogDescription className="wrap-anywhere">
          {dialog?.description ?? (state.error ? null : description)}
        </DialogDescription>
      </DialogHeader>
      <ul className="divide-y divide-border rounded-xl border border-border px-3 text-sm tabular-nums wrap-anywhere empty:hidden">
        {dialog?.details.map((detail) => {
          return (
            <li key={detail} className="py-2">
              {detail}
            </li>
          );
        })}
      </ul>
      {dialog?.groups && (
        <ApprovalGroups groups={dialog.groups} catalog={catalog} />
      )}
    </div>
  );
}

function ReviewLink({ signals }: { signals: ChatActionSignals }) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const watchReturn = useSet(signals.watchReturn$);
  return (
    <a
      className={buttonVariants()}
      href={signals.originalUrl}
      target="_blank"
      rel="noopener noreferrer"
      onClick={() => {
        watchReturn(signal);
      }}
    >
      {t(($) => {
        return $.chat.approval.review;
      })}
    </a>
  );
}

function ApprovalControls({
  signals,
  state,
}: {
  signals: ChatActionSignals;
  state: ReturnType<typeof useApproval>;
}) {
  const { t } = useTranslation();
  const { pending, dialog, approve, handoff, allow, changed, view } = state;
  const { show } = state;
  const signal = useViewSignal();
  const watchReturn = useSet(signals.watchReturn$);
  const reload = useSet(signals.reload$);
  if (!view && state.error) {
    return (
      <Button
        onClick={() => {
          reload();
        }}
      >
        {t(($) => {
          return $.chat.approval.checkStatus;
        })}
      </Button>
    );
  }
  if (
    view?.request.actionType === "connector.authorize" &&
    view.status === "pending"
  ) {
    return (
      <a
        className={buttonVariants()}
        href={signals.originalUrl}
        target="_blank"
        rel="noopener noreferrer"
        onClick={() => {
          watchReturn(signal);
        }}
      >
        {t(($) => {
          return $.connectors.actions.connect;
        })}
      </a>
    );
  }
  // A button labelled Allow always submits. Required reviews have their own entry.
  if (
    handoff ||
    (approve &&
      (changed ||
        dialog?.reviewRequired ||
        dialog?.groups?.length ||
        state.error))
  ) {
    return (
      <Button
        disabled={pending}
        onClick={() => {
          show(true);
        }}
      >
        {t(($) => {
          return $.chat.approval.review;
        })}
      </Button>
    );
  }
  return (
    <>
      {dialog && (
        <Button
          variant="neutral"
          onClick={() => {
            return show(true);
          }}
        >
          {t(($) => {
            return $.chat.approval.details;
          })}
        </Button>
      )}
      {allow}
      {view?.status === "pending" && !approve && (
        <ReviewLink signals={signals} />
      )}
    </>
  );
}

function useApprovalView(signals: ChatActionSignals) {
  const load = useLoadable(signals.view$);
  const last = useLastLoadable(signals.view$);
  // Preserve the same Drive review when the subscription attaches and when
  // receipts change. Hide stale permission policies for other approvals.
  if (
    load.state === "loading" &&
    last.state === "hasData" &&
    last.data?.actionId === signals.actionId &&
    last.data.dialog.driveUpload
  ) {
    return last;
  }
  return load;
}

function useApprovalDescription(
  view: ChatActionView | null,
  expired: boolean,
) {
  const { t } = useTranslation();
  const labels = {
    approved: t(($) => {
      return $.chat.approval.approved;
    }),
    denied: t(($) => {
      return $.chat.approval.denied;
    }),
    completed: t(($) => {
      return $.chat.approval.completed;
    }),
    expired: t(($) => {
      return $.chat.approval.expired;
    }),
    cancelled: t(($) => {
      return $.chat.approval.cancelled;
    }),
  };
  const decision = expired
    ? labels.expired
    : view && view.status !== "pending"
      ? labels[view.status]
      : null;
  const queued =
    decision && view?.continued
      ? t(($) => {
          return $.chat.approval.queued;
        })
      : null;
  const description = decision
    ? queued
      ? decision + " · " + queued
      : decision
    : (view?.dialog.description ??
      t(($) => {
        return $.chat.approval.loading;
      }));
  const icons = {
    pending: ShieldCheck,
    approved: CircleCheck,
    completed: CircleCheck,
    denied: CircleX,
    cancelled: CircleX,
    expired: Hourglass,
  };
  return {
    decision,
    queued,
    description,
    icon: icons[expired ? "expired" : (view?.status ?? "pending")],
    positive: view?.status === "approved" || view?.status === "completed",
  };
}

function useApproval(signals: ChatActionSignals, surface: object) {
  const setDetails = useSet(signals.setDetails$);
  function show(open: boolean) {
    setDetails(surface, open);
  }
  const { t } = useTranslation();
  const load = useApprovalView(signals);
  const selected = useGet(signals.selected$);
  const select = useSet(signals.selectDuration$);
  const changed = useGet(signals.changed$);
  const operation = useLoadableState(signals.operation$);
  const submit = useSet(signals.submit$);
  const signal = useViewSignal();
  const pending = operation === "loading";
  const view = load.state === "hasData" ? load.data : null;
  const dialog = view?.dialog;
  const approve = view?.workspace
    ? { id: "workspace" as const, oauth: view.workspace }
    : dialog?.actions.find((action) => {
        return action.id === "approve";
      });
  const canDeny = permitsDenial(dialog);
  const handoff = hasDirectHandoff(view);
  const durations = approve?.id === "approve" ? approve.durations : [];
  const duration =
    selected && durations.includes(selected) ? selected : durations[0];
  const expired = load.state === "hasData" && !view;
  const error = useApprovalError(
    load.state === "hasError",
    view?.status === "pending",
    operation === "hasError",
    changed,
  );
  const title =
    dialog?.title ??
    t(($) => {
      return $.chat.approval.title;
    });
  const status = useApprovalDescription(view, expired);
  function decide(choice: ChatActionDecision) {
    if (!pending) {
      detach(submit(choice, surface, signal), Reason.DomCallback);
    }
  }
  const allow =
    approve &&
    (duration ? (
      <AllowDurationButton
        options={durations}
        value={duration}
        disabled={pending}
        pending={pending}
        select={select}
        allow={(value) => {
          return decide({ choice: "approve", duration: value });
        }}
      />
    ) : (
      <Button
        pending={pending}
        disabled={pending}
        onClick={() => {
          return decide({ choice: "approve" });
        }}
      >
        {approve.id === "workspace" && approve.oauth.intent !== "ready"
          ? t(($) => {
              return $.chat.approval.connectAndAllow;
            })
          : t(($) => {
              return view?.request.actionType === "subscription.reset"
                ? $.chat.approval.resetCredit
                : $.chat.approval.allow;
            })}
      </Button>
    ));
  return {
    loading: load.state === "loading",
    show,
    canDeny,
    pending,
    dialog,
    approve,
    handoff,
    title,
    ...status,
    permissions$: signals.permissions$,
    error,
    allow,
    changed,
    decide,
    view,
  };
}
function useApprovalError(
  unavailable: boolean,
  actionable: boolean,
  failed: boolean,
  changed: boolean,
) {
  const { t } = useTranslation();
  return unavailable
    ? t(($) => {
        return $.chat.approval.unavailable;
      })
    : !actionable
      ? undefined
      : failed
        ? t(($) => {
            return $.chat.approval.uncertain;
          })
        : changed
          ? t(($) => {
              return $.chat.approval.changed;
            })
          : undefined;
}

function hasDirectHandoff(view: ChatActionView | null) {
  // Delegated authorization must show the connector review page first.
  return (
    view?.request.actionType !== "connector.authorize" &&
    view?.dialog.actions.some((item) => {
      return item.id === "open";
    })
  );
}

function permitsDenial(
  dialog: { actions: readonly { id: string }[] } | undefined,
) {
  return dialog?.actions.some((action) => {
    return action.id === "deny";
  });
}
