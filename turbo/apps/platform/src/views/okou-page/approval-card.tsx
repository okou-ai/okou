import { MailDraftCard } from "./mail-draft-card.tsx";
import { MailDraftBatchCard } from "./mail-draft-batch-card.tsx";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import type { MouseEvent as ReactMouseEvent } from "react";
import type { ChatActionDecision } from "@okouai/api-contracts/contracts/chat-actions";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { useGet, useSet, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { Link2, ShieldCheck } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatActionSignals } from "../../signals/chat-page/chat-action.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { AllowDurationButton } from "./components/allow-duration.tsx";
import { ConnectorReturnLink } from "./directed-shared.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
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

function truncated(root: HTMLElement) {
  return Array.from(root.querySelectorAll("[data-chat-summary]")).some(
    (node) => {
      return node.scrollWidth > node.clientWidth;
    },
  );
}

export function ApprovalCard({
  signals,
  occurrence = signals,
}: {
  readonly occurrence?: object;
  readonly signals: ChatActionSignals;
}) {
  const { t } = useTranslation();
  // Copies share the decision, but only the initiating card owns the modal.
  const open = useGet(signals.details$) === occurrence;
  const state = useApproval(signals, occurrence);
  const {
    pending,
    dialog,
    handoff,
    canDeny,
    title,
    description,
    error,
    allow,
    decide,
    view,
  } = state;
  const mail = useGet(signals.mail$);
  if (
    signals.threadId &&
    view?.status === "pending" &&
    view.request.actionType === "email.review"
  ) {
    return (
      <div>
        {mail &&
          ("draft" in mail ? (
            <MailDraftCard signals={mail.draft} />
          ) : (
            <MailDraftBatchCard signals={mail.batch}>
              <span role="status">
                {t(($) => {
                  return $.chat.approval.unavailable;
                })}
              </span>
            </MailDraftBatchCard>
          ))}
      </div>
    );
  }
  const oauth = view?.request.actionType === "connector.authorize";
  return (
    <div className="@container w-full">
      <ChatActionCard data-testid="chat-action-card">
        <ChatActionCardBody
          icon={
            oauth ? (
              <ConnectorConfirmationIcon signals={signals} />
            ) : (
              <ShieldCheck aria-hidden size={22} />
            )
          }
          title={
            oauth
              ? t(($) => {
                  return $.chat.connectorConfirmation.title;
                })
              : title
          }
          description={
            oauth && view.status === "pending"
              ? t(($) => {
                  return $.chat.connectorConfirmation.description;
                })
              : description
          }
          error={error}
        >
          <ApprovalControls signals={signals} state={state} />
        </ChatActionCardBody>
      </ChatActionCard>
      <Dialog open={open} onOpenChange={state.show}>
        <DialogContent maxWidth="md">
          <DialogHeader>
            <DialogTitle className="wrap-anywhere">{title}</DialogTitle>
            <DialogDescription className="wrap-anywhere">
              {dialog?.description ?? description}
            </DialogDescription>
          </DialogHeader>
          <ul className="space-y-2 text-sm wrap-anywhere">
            {dialog?.details.map((detail) => {
              return <li key={detail}>{detail}</li>;
            })}
          </ul>
          {error && (
            <p role="alert" className="text-sm text-destructive">
              {error}
            </p>
          )}
          <DialogFooter>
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
                  return $.chat.approval.review;
                })}
              </Button>
            )}
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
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
  if (view?.request.actionType === "connector.authorize") {
    return view.status === "pending" ? (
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
    ) : null;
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
      {approve && (
        <div
          onClickCapture={(event) => {
            reviewBeforeApproval(
              event,
              changed || Boolean(dialog?.reviewRequired),
              show,
            );
          }}
        >
          {allow}
        </div>
      )}
      {handoff && (
        <Button
          disabled={pending}
          onClick={() => {
            return show(true);
          }}
        >
          {t(($) => {
            return $.chat.approval.review;
          })}
        </Button>
      )}
      {view?.status === "pending" && !approve && !handoff && (
        <a
          className={buttonVariants()}
          href={signals.originalUrl}
          onClick={() => {
            watchReturn(signal);
          }}
        >
          {t(($) => {
            return $.chat.approval.review;
          })}
        </a>
      )}
      {!signals.threadId &&
        view?.status === "completed" &&
        view.request.actionType === "connector.connect" && (
          <ConnectorReturnLink threadId={view.threadId} />
        )}
    </>
  );
}

function useApproval(signals: ChatActionSignals, surface: object) {
  const setDetails = useSet(signals.setDetails$);
  function show(open: boolean) {
    setDetails(surface, open);
  }
  const { t } = useTranslation();
  const load = useLoadable(signals.view$);
  const selected = useGet(signals.selected$);
  const select = useSet(signals.selectDuration$);
  const changed = useGet(signals.changed$);
  const [operation, submit] = useLoadableSet(signals.submit$);
  const signal = useViewSignal();
  const saving = useGet(signals.saving$);
  const pending = saving || operation.state === "loading";
  const view = load.state === "hasData" ? load.data : null;
  const dialog = view?.dialog;
  const approve = dialog?.actions.find((action) => {
    return action.id === "approve";
  });
  const canDeny = permitsDenial(dialog);
  const handoff = dialog?.actions.some((item) => {
    return item.id === "open";
  });
  const duration =
    selected && approve?.durations.includes(selected)
      ? selected
      : approve?.durations[0];
  const error = useApprovalError(
    load.state === "hasError" || (load.state === "hasData" && !view),
    operation.state === "hasError",
    changed,
  );
  const title =
    dialog?.title ??
    t(($) => {
      return $.chat.approval.title;
    });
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
  const description = !view
    ? t(($) => {
        return $.chat.approval.loading;
      })
    : view.status === "pending"
      ? view.dialog.description
      : labels[view.status] +
        (view.continued
          ? " · " +
            t(($) => {
              return $.chat.approval.queued;
            })
          : "");
  function decide(choice: ChatActionDecision) {
    if (!pending) {
      detach(submit(choice, surface, signal), Reason.DomCallback);
    }
  }
  const allow =
    approve &&
    (duration ? (
      <AllowDurationButton
        options={approve.durations}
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
        {t(($) => {
          return $.chat.approval.allow;
        })}
      </Button>
    ));
  return {
    show,
    canDeny,
    pending,
    dialog,
    approve,
    handoff,
    title,
    description,
    error,
    allow,
    changed,
    decide,
    view,
  };
}
function reviewBeforeApproval(
  event: ReactMouseEvent<HTMLDivElement>,
  mustReview: boolean,
  show: (open: boolean) => void,
) {
  const root = event.currentTarget.closest<HTMLElement>(
    '[data-slot="chat-card"]',
  );
  const menu =
    event.target instanceof Element &&
    event.target.closest('[aria-haspopup="menu"],[role="menuitem"]');
  if (!menu && (mustReview || !root || truncated(root))) {
    event.preventDefault();
    event.stopPropagation();
    show(true);
  }
}
function useApprovalError(
  unavailable: boolean,
  failed: boolean,
  changed: boolean,
) {
  const { t } = useTranslation();
  return unavailable
    ? t(($) => {
        return $.chat.approval.unavailable;
      })
    : failed
      ? t(($) => {
          return $.chat.approval.failed;
        })
      : changed
        ? t(($) => {
            return $.chat.approval.changed;
          })
        : undefined;
}

function permitsDenial(
  dialog: { actions: readonly { id: string }[] } | undefined,
) {
  return dialog?.actions.some((action) => {
    return action.id === "deny";
  });
}
