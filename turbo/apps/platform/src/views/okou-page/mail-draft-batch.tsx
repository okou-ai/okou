import { WorkspacePanelClose } from "./workspace-panel-toggle.tsx";
import { GmailSendReview } from "./gmail-send-review.tsx";
import { useGoogleRemediation } from "./google-approval.tsx";
import { Collapsible } from "@base-ui/react/collapsible";
import type {
  MailDraft,
  MailDraftBatchMember,
} from "@okouai/api-contracts/contracts/mail";
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import {
  Panel,
  PanelHeader,
  PanelTitle,
  PanelControls,
  PanelBody,
  PanelFooter,
  Button,
  buttonVariants,
  Checkbox,
  cn,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Skeleton,
} from "@okouai/ui";
import {
  type Loadable,
  useGet,
  useLastLoadable,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertCircle,
  ChevronRight,
  CircleCheck,
  Clock,
  ExternalLink,
  Loader2,
  Mail,
  Send,
  Trash,
} from "lucide-react";
import type { CSSProperties, ReactElement } from "react";
import type { Computed } from "ccstate";
import { useTranslation } from "react-i18next";

import {
  idleBatchDetail$,
  isBatchRowSelected,
  type MailDraftBatchRow,
  type MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import type {
  MailConfirmation,
  MailResult,
} from "../../signals/chat-page/thread-mail.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { smoothMailDraftExpansion$ } from "../../signals/external/feature-switch.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { MailFilters, MailResultText } from "./mail-list-controls.tsx";
import { MailDraftStatusBadge } from "./mail-draft-card.tsx";
import { isGmailTrashBlock } from "../../signals/chat-page/mail-draft.ts";
import {
  getMailDraftProviderUrl,
  GmailReadApproval,
  GmailTrashRecovery,
  MailBounceNotice,
  MailDraftDetails,
  mailSendClass,
} from "./mail-draft-panel.tsx";

/** Focus ring that stays visible on a checked (primary-filled) box. */
const BATCH_CHECKBOX_CLASS_NAME =
  "focus-visible:ring-offset-2 focus-visible:ring-offset-background";

interface BatchProps {
  readonly signals: MailDraftBatchSignals;
}

interface PanelMember {
  readonly mailDraftId: string;
  readonly status: MailDraftBatchMember["status"];
  readonly element: ReactElement;
}

export function MailDraftBatchPanel({
  signals,
  onClose,
  showCloseButton = true,
}: BatchProps & {
  readonly onClose?: () => void;
  readonly showCloseButton?: boolean;
}) {
  const stored = useLastLoadable(signals.storedBatch$);
  const rowById = useGet(signals.rowById$);
  const reviewStatuses = useGet(signals.reviewStatuses$);
  const rows = useLastLoadable(signals.rows$);
  const [confirmation, confirm] = useLoadableSet(signals.confirm$);
  const running = useGet(signals.running$);
  const confirming = running || confirmation.state === "loading";
  const { t } = useTranslation();
  const title =
    stored.state === "hasData" && stored.data
      ? stored.data.title
      : t(($) => {
          return $.chat.mail.batch.review;
        });
  const knownMembers =
    stored.state === "hasData" && stored.data
      ? stored.data.drafts.map((member) => {
          return reviewStatuses.has(member.mailDraftId)
            ? { ...member, status: reviewStatuses.get(member.mailDraftId)! }
            : member;
        })
      : [];
  // Filters share the same row elements until the underlying mail data changes.
  const members = (rows.state === "hasData" ? rows.data : knownMembers).map(
    (member): PanelMember => {
      return {
        mailDraftId: member.mailDraftId,
        status: member.status,
        element: (
          <MailDraftBatchListRow
            key={member.mailDraftId}
            row$={rowById.get(member.mailDraftId)!}
            resolved={"signals" in member ? member : undefined}
            batchTitle={title}
            signals={signals}
          />
        ),
      };
    },
  );
  return (
    <Panel
      render={<section />}
      aria-label={title}
      data-testid="mail-draft-batch-panel"
      data-chat-thread-container-id={signals.threadId}
      data-mail-draft-batch-panel={signals.href}
      tabIndex={-1}
      className="outline-none"
    >
      <PanelHeader>
        <Mail size={18} className="shrink-0 text-muted-foreground" />
        <PanelTitle render={<h1 />} className="flex-1">
          {title}
        </PanelTitle>
        {onClose && showCloseButton ? (
          <PanelControls
            close={
              <WorkspacePanelClose
                disabled={confirming}
                aria-label={t(($) => {
                  return $.chat.mail.manager.close;
                })}
                onClick={onClose}
              />
            }
          />
        ) : null}
      </PanelHeader>
      <MailFilters
        signals={signals}
        rows={members}
        batchTotal={knownMembers.length || members.length}
      />
      <MailDraftBatchRows
        signals={signals}
        members={members}
        failed={rows.state === "hasError"}
      />
      <MailDraftBatchFooter signals={signals} confirming={confirming} />
      <MailDraftBatchConfirmation
        signals={signals}
        confirming={confirming}
        confirm={confirm}
      />
    </Panel>
  );
}

function mailDraftBatchPanelElement(href: string): HTMLElement | undefined {
  return [
    ...document.querySelectorAll<HTMLElement>("[data-mail-draft-batch-panel]"),
  ].find((element) => {
    return element.dataset.mailDraftBatchPanel === href;
  });
}

function MailDraftBatchSelection({
  signals,
  members,
}: BatchProps & { readonly members: readonly PanelMember[] }) {
  const { t } = useTranslation();
  const policy = useGet(signals.selectionPolicy$);
  const initial = useLastLoadable(signals.initialSelection$);
  const rowsLoadable = useLastLoadable(signals.rows$);
  const expanded = useGet(signals.expanded$);
  const pending = useGet(signals.pending$);
  const selectAll = useSet(signals.selectAll$);
  const signal = useViewSignal();
  const expand = useSet(signals.expand$);
  const hasDrafts = members.some((member) => {
    return member.status === "draft";
  });
  let allSelected = false;
  let someSelected = false;
  let selectAllDisabled = !hasDrafts || pending !== null;
  if (rowsLoadable.state === "hasData") {
    const readyRows = rowsLoadable.data.filter((row) => {
      return row.ready;
    });
    const initialSet = initial.state === "hasData" ? initial.data : undefined;
    const selectedCount = readyRows.filter((row) => {
      return isBatchRowSelected(row.mailDraftId, true, policy, initialSet);
    }).length;
    allSelected = readyRows.length > 0 && selectedCount === readyRows.length;
    someSelected = selectedCount > 0;
    selectAllDisabled = readyRows.length === 0 || pending !== null;
  } else {
    allSelected =
      policy.mode === "all" && policy.deselected.size === 0 && hasDrafts;
    someSelected =
      (policy.mode === "all" && hasDrafts) ||
      (policy.mode === "none" && policy.selected.size > 0) ||
      (policy.mode === "initial" &&
        [...policy.overrides.values()].some(Boolean));
  }
  const allExpanded = members.every((member) => {
    return expanded.has(member.mailDraftId);
  });
  const selectAllLabel = t(($) => {
    return $.chat.mail.batch.selectReady;
  });
  return (
    <>
      {hasDrafts ? (
        <>
          <Checkbox
            checked={allSelected}
            indeterminate={someSelected && !allSelected}
            disabled={selectAllDisabled}
            className={BATCH_CHECKBOX_CLASS_NAME}
            aria-label={selectAllLabel}
            onCheckedChange={(checked) => {
              detach(selectAll(checked, signal), Reason.DomCallback);
            }}
          />
          <span className="truncate text-xs text-muted-foreground">
            {selectAllLabel}
          </span>
        </>
      ) : null}
      <Button
        type="button"
        variant="quiet"
        size="sm"
        className="ml-auto shrink-0"
        onClick={() => {
          expand(
            members.map((member) => {
              return member.mailDraftId;
            }),
            !allExpanded,
            signal,
          );
        }}
      >
        {allExpanded
          ? t(($) => {
              return $.chat.mail.batch.collapseAll;
            })
          : t(($) => {
              return $.chat.mail.batch.expandAll;
            })}
      </Button>
    </>
  );
}

function MailDraftBatchRows({
  signals,
  members,
  failed,
}: BatchProps & {
  readonly members: readonly PanelMember[];
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  const filter = useGet(signals.filter$);
  const limit = useGet(signals.visibleLimit$);
  const scrollEndRef = useSet(signals.scrollEndRef$);
  const rowsRef = useSet(signals.rowsRefs[filter]);
  const matching = failed
    ? []
    : filter === "all"
      ? members
      : members.filter((member) => {
          return member.status === filter;
        });
  const visible = matching.slice(0, limit);
  const noDraftsLeft =
    filter === "draft" &&
    members.every((member) => {
      return member.status === "sent" || member.status === "deleted";
    });
  return (
    <>
      <div className="flex shrink-0 items-center gap-2 border-y border-border/60 px-4 py-1">
        {matching.length > 0 ? (
          <MailDraftBatchSelection signals={signals} members={matching} />
        ) : (
          <p className="flex min-h-8 items-center text-sm text-muted-foreground">
            {t(($) => {
              if (failed) {
                return $.chat.mail.manager.loadError;
              }
              return noDraftsLeft
                ? $.chat.mail.batch.noDrafts
                : $.chat.mail.manager.noMatches;
            })}
          </p>
        )}
      </div>
      <PanelBody
        ref={rowsRef}
        data-testid="mail-draft-batch-scroll"
        className="overscroll-contain px-4"
      >
        {visible.map((member) => {
          return member.element;
        })}
        {visible.length < matching.length ? (
          <div
            key={`${filter}-${String(limit)}`}
            ref={scrollEndRef}
            aria-hidden="true"
          />
        ) : null}
      </PanelBody>
    </>
  );
}

// Keep shared rows mounted across filters. A newly visible row can also use
// the full review's already-resolved value on its first render.
function MailDraftBatchListRow({
  signals,
  row$,
  resolved,
  batchTitle,
}: BatchProps & {
  readonly row$: Computed<Promise<MailDraftBatchRow | null>>;
  readonly resolved: MailDraftBatchRow | undefined;
  readonly batchTitle: string;
}) {
  const current = useLastLoadable(row$);
  // Never show a previously actionable row after its own refresh failed.
  const row =
    current.state === "hasData"
      ? current.data
      : current.state === "hasError" && !resolved?.readFailed
        ? undefined
        : resolved;
  if (row === null) {
    return null;
  }
  return row ? (
    <MailDraftBatchEmail row={row} signals={signals} batchTitle={batchTitle} />
  ) : (
    <MailDraftBatchRowSkeleton />
  );
}

/** One row's resting geometry: checkbox column and two text lines, 57px. */
function MailDraftBatchRowSkeleton() {
  return (
    <div
      aria-busy="true"
      className="flex items-center gap-2 border-b border-border/60 py-1.5 last:border-b-0"
    >
      <Skeleton className="size-4 shrink-0 rounded-md" />
      <div className="flex h-11 min-w-0 flex-1 flex-col justify-center gap-1.5 px-2">
        <Skeleton className="h-3.5 w-1/2 rounded" />
        <Skeleton className="h-3 w-1/3 rounded" />
      </div>
    </div>
  );
}

interface BatchEmailProps extends BatchProps {
  readonly row: MailDraftBatchRow;
  readonly batchTitle: string;
}

function useBatchExpansion(
  row: MailDraftBatchRow,
  signals: MailDraftBatchSignals,
  discarded: boolean,
) {
  const expanded = useGet(signals.expanded$).has(row.mailDraftId) && !discarded;
  const preload = useGet(smoothMailDraftExpansion$) && expanded;
  // Base UI measures on mount, before even a cached Promise can resolve in the panel.
  const detail = useLastLoadable<MailDraft | null | undefined>(
    preload ? row.signals.draft$ : idleBatchDetail$,
  );
  let initialDetail: Loadable<MailDraft | null> | undefined;
  if (detail.state === "hasError") {
    initialDetail = detail;
  } else if (detail.state === "hasData" && detail.data !== undefined) {
    initialDetail = { state: detail.state, data: detail.data };
  }
  return {
    expanded,
    initialDetail,
    loading: preload && !initialDetail,
  };
}

function useBatchEmailState(
  row: MailDraftBatchRow,
  signals: MailDraftBatchSignals,
) {
  const outcome = useGet(row.signals.outcome$);
  const activeDraft = useGet(signals.activeDraft$);
  const pending = useGet(signals.pending$);
  const inProgressAction =
    activeDraft === row.signals && pending !== null ? pending.action : null;
  const draft = row.draft;
  const discarded = draft?.status === "deleted" || outcome === "deleted";
  const sent = draft?.status === "sent";
  const settled = sent || discarded;
  const queued =
    !settled && (draft?.status === "queued" || outcome === "queued");
  const locked = settled || queued;
  const unknown =
    !locked && (outcome === "unknown" || draft?.gmailReview === "trashing");
  const idle = !locked && !unknown && inProgressAction === null;
  const trashBlock = isGmailTrashBlock(outcome) ? outcome : null;
  const expansion = useBatchExpansion(row, signals, discarded);
  return {
    ...expansion,
    draft,
    discarded,
    sent,
    queued,
    unknown,
    inProgressAction,
    ready: row.ready && idle,
    discardable: row.discardable && idle,
    failed: outcome === "failed" || trashBlock !== null,
    trashBlock,
  };
}

type BatchEmailState = ReturnType<typeof useBatchEmailState>;

interface BatchEmailViewProps extends BatchEmailProps {
  readonly state: BatchEmailState;
}

type BatchStatusTone = Parameters<typeof MailDraftStatusBadge>[0]["status"];

function MailDraftBatchEmailStatus({
  row,
  state,
}: {
  readonly row: MailDraftBatchRow;
  readonly state: BatchEmailState;
}) {
  const { t } = useTranslation();
  const { draft, sent, queued, discarded, unknown, inProgressAction, failed } =
    state;
  const gmailReview = draft?.gmailReview;
  let label: string;
  let tone: BatchStatusTone;
  let icon = null;
  const spinner = (
    <Loader2 aria-hidden="true" className="shrink-0 motion-safe:animate-spin" />
  );
  if (draft?.bounces?.length) {
    label = t(($) => {
      return $.chat.mail.status.bounced;
    });
    tone = "bounced";
  } else if (sent) {
    label = t(($) => {
      return $.chat.mail.status.sent;
    });
    tone = "sent";
  } else if (discarded) {
    label =
      gmailReview === "trashed"
        ? t(($) => {
            return $.chat.mail.gmailTrashed;
          })
        : t(($) => {
            return $.chat.mail.batch.discarded;
          });
    tone = "deleted";
  } else if (unknown) {
    label = t(($) => {
      return $.chat.mail.batch.unknown;
    });
    tone = "unknown";
  } else if (inProgressAction === "delete") {
    label = t(($) => {
      return $.chat.mail.batch.discarding;
    });
    tone = "deleted";
    icon = spinner;
  } else if (inProgressAction === "send" || draft?.status === "sending") {
    label = t(($) => {
      return $.chat.mail.status.sending;
    });
    tone = "sending";
    icon = spinner;
  } else if (queued) {
    label = t(($) => {
      return $.chat.mail.status.queued;
    });
    tone = "queued";
    icon = <Clock aria-hidden="true" className="shrink-0" />;
  } else if (failed) {
    label = t(($) => {
      return $.chat.mail.batch.failed;
    });
    tone = "failed";
  } else if (draft?.accessStatus === "reconnect") {
    label = t(($) => {
      return $.chat.mail.needReconnect;
    });
    tone = "reconnect";
  } else if (gmailReview === "approval") {
    label = t(($) => {
      return $.chat.mail.gmailRead;
    });
    tone = "unknown";
  } else if (row.readFailed) {
    label = t(($) => {
      return $.chat.mail.manager.loadError;
    });
    tone = "unknown";
  } else if (!draft) {
    label = t(($) => {
      return $.chat.mail.unavailable;
    });
    tone = "unknown";
  } else {
    return null;
  }
  // A fixed minimum slot: Sending → Sent / Failed / Outcome unknown changes the
  // label in place without re-wrapping the title beside it.
  return (
    <span
      className="flex min-w-0 max-w-[40%] shrink-0 justify-end sm:min-w-28"
      role="status"
    >
      <MailDraftStatusBadge
        key={label}
        status={tone}
        title={label}
        className="motion-safe:animate-mail-batch-status-in"
        icon={icon}
      >
        {label}
      </MailDraftStatusBadge>
    </span>
  );
}

/**
 * The collapsed row names its first recipient and counts the rest, like the
 * single email card. A first recipient that is only Cc or Bcc keeps its label.
 */
function useBatchRecipientSummary(draft: MailReviewDraft | null) {
  const { t } = useTranslation();
  const to = draft?.to ?? [];
  const cc = draft?.cc ?? [];
  const bcc = draft?.bcc ?? [];
  const total = to.length + cc.length + bcc.length;
  let first: string | undefined = to[0];
  if (!first && cc[0]) {
    first = `${t(($) => {
      return $.chat.mail.cc;
    })} ${cc[0]}`;
  } else if (!first && bcc[0]) {
    first = `${t(($) => {
      return $.chat.mail.bcc;
    })} ${bcc[0]}`;
  }
  if (!first) {
    return {
      text: t(($) => {
        return $.chat.mail.noRecipient;
      }),
      missing: true,
    };
  }
  return { text: total > 1 ? `${first} +${total - 1}` : first, missing: false };
}

function useBatchRowIdentity(
  row: MailDraftBatchRow,
  state: BatchEmailState,
  batchTitle: string,
) {
  const { t } = useTranslation();
  // A discarded row keeps naming the email it was, not "(No subject)".
  const draft = state.draft ?? (state.discarded ? row.snapshot : null);
  const summary = useBatchRecipientSummary(draft);
  const subject =
    draft?.subject ||
    t(($) => {
      return $.chat.mail.noSubject;
    });
  const recipients = draft
    ? [...draft.to, ...draft.cc, ...draft.bcc].join(", ")
    : "";
  const rowTitle = recipients || subject;
  return {
    summary,
    subject,
    recipients,
    showSubject: subject !== batchTitle,
    accessibleTitle:
      recipients && subject !== batchTitle
        ? `${rowTitle} · ${subject}`
        : rowTitle,
  };
}

function MailDraftBatchEmailHeader({
  row,
  signals,
  batchTitle,
  state,
}: BatchEmailViewProps) {
  const { t } = useTranslation();
  const policy = useGet(signals.selectionPolicy$);
  const initial = useLastLoadable(signals.initialSelection$);
  const signal = useViewSignal();
  const pending = useGet(signals.pending$);
  const select = useSet(signals.select$);
  const { ready, sent, discarded, expanded, loading } = state;
  const initialSet = initial.state === "hasData" ? initial.data : undefined;
  const checked = isBatchRowSelected(
    row.mailDraftId,
    ready,
    policy,
    initialSet,
  );
  const { summary, subject, recipients, showSubject, accessibleTitle } =
    useBatchRowIdentity(row, state, batchTitle);
  return (
    <div
      className={cn(
        "-mx-2 flex items-center gap-2 rounded-lg px-2 transition-colors",
        checked
          ? "bg-state-selected hover:bg-state-selected-hover"
          : !discarded && "hover:bg-state-hover",
      )}
    >
      {sent || discarded ? (
        <span className="size-4 shrink-0" aria-hidden="true" />
      ) : (
        <Checkbox
          checked={checked}
          disabled={!ready || pending !== null}
          className={BATCH_CHECKBOX_CLASS_NAME}
          aria-description={recipients || summary.text}
          aria-label={t(
            ($) => {
              return $.chat.mail.batch.selectEmail;
            },
            { subject },
          )}
          onCheckedChange={(checked) => {
            detach(
              select(row.mailDraftId, checked, signal),
              Reason.DomCallback,
            );
          }}
        />
      )}
      <Collapsible.Trigger
        disabled={discarded}
        aria-busy={loading || undefined}
        aria-label={
          expanded
            ? t(
                ($) => {
                  return $.chat.mail.batch.collapseEmail;
                },
                { subject: accessibleTitle },
              )
            : t(
                ($) => {
                  return $.chat.mail.batch.expandEmail;
                },
                { subject: accessibleTitle },
              )
        }
        className="flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-md px-2 py-1 text-left text-foreground outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background disabled:cursor-default"
      >
        {loading ? (
          <Loader2
            aria-hidden="true"
            className="size-4 shrink-0 text-muted-foreground motion-safe:animate-spin"
          />
        ) : (
          <ChevronRight
            aria-hidden="true"
            className={cn(
              "size-4 shrink-0 text-muted-foreground motion-safe:transition-transform motion-safe:duration-200 motion-safe:ease-out",
              expanded && "rotate-90",
            )}
          />
        )}
        <span className="min-w-0 flex-1">
          <span
            className={cn(
              "block text-sm font-medium",
              expanded ? "break-words whitespace-normal" : "truncate",
              (summary.missing || discarded) && "text-muted-foreground",
            )}
          >
            {summary.text}
          </span>
          {showSubject ? (
            <span className="block truncate text-xs font-normal text-muted-foreground">
              {subject}
            </span>
          ) : null}
        </span>
      </Collapsible.Trigger>
      <MailDraftBatchEmailStatus row={row} state={state} />
    </div>
  );
}

// Seed the first measurement, then let the panel own updates through its close transition.
function panelDetail(
  state: BatchEmailState,
  current: Loadable<MailDraft | null>,
) {
  return current.state === "loading" && state.initialDetail
    ? state.initialDetail
    : current;
}

function MailDraftBatchEmailActions({
  row,
  signals,
  state,
}: BatchEmailViewProps) {
  const { t } = useTranslation();
  const pending = useGet(signals.pending$);
  const prepare = useSet(signals.prepareRow$);
  const refresh = useSet(row.signals.reloadDraft$);
  const signal = useViewSignal();
  const { draft, unknown, discarded, sent, discardable, ready } = state;
  const detail = panelDetail(state, useLoadable(row.signals.draft$));
  const providerUrl =
    detail.state === "hasData" && detail.data
      ? getMailDraftProviderUrl(detail.data)
      : undefined;
  return (
    <div className="mt-2 flex flex-wrap items-center gap-2">
      {/* The icon, not the button padding, lines up with the text column. */}
      {!sent && !discarded ? (
        <Button
          type="button"
          variant="quiet"
          size="sm"
          className="-ml-3 text-destructive hover:text-destructive"
          disabled={!discardable || pending !== null}
          onClick={() => {
            detach(
              prepare("delete", row.mailDraftId, signal),
              Reason.DomCallback,
            );
          }}
        >
          <Trash size={14} />
          {draft?.gmailReview
            ? t(($) => {
                return $.chat.mail.gmailTrash;
              })
            : t(($) => {
                return $.chat.mail.batch.discard;
              })}
        </Button>
      ) : null}
      <div className="ml-auto flex flex-wrap items-center justify-end gap-2">
        {unknown || draft?.status === "sending" ? (
          <Button
            type="button"
            variant="quiet"
            size="sm"
            onClick={() => {
              refresh();
            }}
          >
            {t(($) => {
              return $.chat.mail.refreshStatus;
            })}
          </Button>
        ) : null}
        {providerUrl && !discarded ? (
          <a
            href={providerUrl}
            target="_blank"
            rel="noreferrer"
            className={buttonVariants({ variant: "quiet", size: "sm" })}
          >
            <ExternalLink size={14} />
            {t(
              ($) => {
                return $.chat.mail.openInProvider;
              },
              { provider: draft?.provider === "gmail" ? "Gmail" : "Outlook" },
            )}
          </a>
        ) : null}
        {!sent && !discarded && !state.queued ? (
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={!ready || pending !== null}
            onClick={() => {
              detach(
                prepare("send", row.mailDraftId, signal),
                Reason.DomCallback,
              );
            }}
          >
            <Send size={14} />
            {t(($) => {
              return $.chat.actions.send;
            })}
          </Button>
        ) : null}
      </div>
    </div>
  );
}

function BatchRecipientLines({ draft }: { readonly draft: MailReviewDraft }) {
  const { t } = useTranslation();
  return (
    <>
      {draft.to.length > 0 ? (
        <span className="block">
          {t(
            ($) => {
              return $.chat.mail.toRecipients;
            },
            { recipients: draft.to.join(", ") },
          )}
        </span>
      ) : null}
      {draft.cc.length > 0 ? (
        <span className="block">
          {t(($) => {
            return $.chat.mail.cc;
          })}{" "}
          {draft.cc.join(", ")}
        </span>
      ) : null}
      {draft.bcc.length > 0 ? (
        <span className="block">
          {t(($) => {
            return $.chat.mail.bcc;
          })}{" "}
          {draft.bcc.join(", ")}
        </span>
      ) : null}
    </>
  );
}

function BatchMessageHeader({ draft }: { readonly draft: MailDraft }) {
  const { t } = useTranslation();
  return (
    <div className="break-words text-xs leading-5 text-muted-foreground">
      <div>
        {t(
          ($) => {
            return $.chat.mail.batch.fromSender;
          },
          {
            sender: draft.fromName
              ? `${draft.fromName} <${draft.from}>`
              : draft.from,
          },
        )}
      </div>
      {draft.to.length > 1 || draft.cc.length > 0 || draft.bcc.length > 0 ? (
        <BatchRecipientLines draft={draft} />
      ) : null}
      <MailBounceNotice draft={draft} className="mt-1" />
    </div>
  );
}

function MailDraftBatchEmailDetails({
  row,
  state,
}: {
  readonly row: MailDraftBatchRow;
  readonly state: BatchEmailState;
}) {
  const detail = panelDetail(state, useLastLoadable(row.signals.draft$));
  if (detail.state === "loading") {
    return <Skeleton className="h-16 w-full rounded" />;
  }
  if (detail.state === "hasError") {
    return <BatchUnavailableDetails draft={state.draft} readFailed />;
  }
  const draft = detail.data;
  if (draft?.gmailReview === "approval") {
    return <GmailReadApproval signals={row.signals} />;
  }
  if (draft?.detailAvailable && draft.accessStatus !== "reconnect") {
    return (
      <MailDraftDetails
        compactHeader={<BatchMessageHeader draft={draft} />}
        draft={draft}
        signals={row.signals}
      />
    );
  }
  return <BatchUnavailableDetails draft={draft} readFailed={row.readFailed} />;
}

function MailDraftBatchEmail({ row, signals, batchTitle }: BatchEmailProps) {
  const { t } = useTranslation();
  const expand = useSet(signals.expand$);
  const signal = useViewSignal();
  const state = useBatchEmailState(row, signals);
  return (
    <Collapsible.Root
      open={state.expanded && !state.loading}
      onOpenChange={() => {
        // A second press while the panel is still closed cancels the request.
        expand([row.mailDraftId], !state.expanded, signal);
      }}
      data-testid="mail-draft-batch-row"
      data-mail-draft-id={row.mailDraftId}
      className="border-b border-border/60 py-1.5 last:border-b-0"
    >
      <MailDraftBatchEmailHeader
        row={row}
        signals={signals}
        batchTitle={batchTitle}
        state={state}
      />
      {state.unknown ? (
        <p className="pb-2 pl-14 pr-2 pt-0.5 text-xs text-muted-foreground">
          {state.draft?.gmailReview === "trashing"
            ? t(($) => {
                return $.chat.mail.gmailTrashUnknown;
              })
            : t(($) => {
                return $.chat.mail.batch.unknownDescription;
              })}
        </p>
      ) : null}
      {/* Base UI measures the panel and keeps its content mounted until the
          close transition ends. Reduced motion opens and closes in one step. */}
      <Collapsible.Panel className="h-[var(--collapsible-panel-height)] overflow-hidden data-starting-style:h-0 data-ending-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out">
        <div className="pb-2 sm:pl-14">
          <MailDraftBatchEmailDetails row={row} state={state} />
          {state.trashBlock && state.draft?.status === "draft" ? (
            <GmailTrashRecovery
              block={state.trashBlock}
              signals={row.signals}
            />
          ) : null}
          {!state.discarded ? (
            <MailDraftBatchEmailActions
              row={row}
              signals={signals}
              batchTitle={batchTitle}
              state={state}
            />
          ) : null}
        </div>
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function BatchUnavailableDetails({
  draft,
  readFailed,
}: {
  readonly draft: MailReviewDraft | null;
  readonly readFailed: boolean;
}) {
  const { t } = useTranslation();
  return (
    <p className="py-3 text-sm text-muted-foreground">
      {readFailed
        ? t(($) => {
            return $.chat.mail.manager.loadError;
          })
        : draft?.accessStatus === "reconnect"
          ? t(
              ($) => {
                return $.chat.mail.reconnectDescription;
              },
              { provider: draft.provider === "gmail" ? "Gmail" : "Outlook" },
            )
          : t(($) => {
              return $.chat.mail.unavailable;
            })}
    </p>
  );
}

/** The confirmed queue's progress: results arrive as concurrent sends settle. */
function batchSendProgress<Row extends MailDraftBatchRow>(
  pending: MailConfirmation<Row>,
  result: MailResult | null,
) {
  const total = pending.mails.length;
  const done = result
    ? result.succeeded +
      result.queued +
      result.failed +
      result.awaitingConfirmation +
      result.skipped +
      result.notStarted
    : 0;
  return { total, done };
}

function MailDraftBatchResult({
  result,
  google,
}: {
  readonly result: MailResult;
  readonly google: boolean;
}) {
  const showSkipped = google && result.skipped > 0;
  const clean =
    !showSkipped &&
    result.failed === 0 &&
    result.awaitingConfirmation === 0 &&
    result.notStarted === 0;
  return (
    <span
      role="status"
      className="flex min-w-0 items-center gap-1.5 text-xs text-foreground motion-safe:animate-mail-batch-content-in"
    >
      {clean ? (
        <CircleCheck
          aria-hidden="true"
          className="size-3.5 shrink-0 text-emerald-600 dark:text-emerald-400"
        />
      ) : (
        <AlertCircle
          aria-hidden="true"
          className={cn(
            "size-3.5 shrink-0",
            result.failed > 0
              ? "text-destructive"
              : "text-amber-600 dark:text-amber-400",
          )}
        />
      )}
      <span className={cn("min-w-0", !showSkipped && "truncate")}>
        <MailResultText result={result} showSkipped={showSkipped} />
      </span>
    </span>
  );
}

function BatchApproval({ signals }: BatchProps) {
  const signal = useViewSignal();
  const remediation = useGoogleRemediation();
  const denyApproval = useSet(signals.denyApproval$);
  function deny(requestId: string) {
    return denyApproval(requestId, signal);
  }

  return (
    <GmailSendReview
      review$={signals.approval$}
      onDeny={remediation ? deny : undefined}
    />
  );
}

function MailDraftBatchFooter({
  signals,
  confirming,
}: BatchProps & {
  readonly confirming: boolean;
}) {
  const { t } = useTranslation();
  // Last-value reads: a recount after each send result keeps showing the
  // previous count instead of flashing a placeholder.
  const selected = useLastLoadable(signals.selectedDrafts$);
  const rows = useLastLoadable(signals.rows$);
  const pending = useGet(signals.pending$);
  const result = useGet(signals.result$);
  const prepare = useSet(signals.prepare$);
  const signal = useViewSignal();
  const count = selected.state === "hasData" ? selected.data.length : null;
  const google =
    useGoogleRemediation() &&
    rows.state === "hasData" &&
    rows.data.some((row) => {
      return row.draft?.provider === "gmail";
    });
  const noDrafts =
    rows.state === "hasData" &&
    rows.data.every((row) => {
      return (
        row.status !== "draft" &&
        row.status !== "queued" &&
        row.status !== "sending"
      );
    });
  if (noDrafts && !result) {
    return null;
  }
  const sending = confirming && pending?.action === "send";
  const progress =
    sending && pending ? batchSendProgress(pending, result) : null;
  // While the queue runs, the action keeps the count that was confirmed.
  const shownCount = progress ? progress.total : count;
  let status;
  if (progress) {
    status = <BatchFooterProgress {...progress} />;
  } else if (result && pending === null) {
    status = <MailDraftBatchResult result={result} google={google} />;
  } else if (count === null) {
    status = <Skeleton className="h-4 w-16" />;
  } else {
    status = (
      <span className="text-xs text-muted-foreground">
        {t(
          ($) => {
            return $.chat.mail.manager.selected;
          },
          { quantity: count },
        )}
      </span>
    );
  }
  return (
    <>
      <BatchApproval signals={signals} />
      <PanelFooter className="relative flex min-h-[57px] flex-wrap items-center justify-end gap-2 border-t border-border/60 px-4 py-3">
        <div className="mr-auto flex min-w-0 items-center">{status}</div>
        {noDrafts ? null : (
          <Button
            type="button"
            size="sm"
            className={mailSendClass(google)}
            disabled={pending !== null || !count}
            onClick={() => {
              detach(prepare("send", signal), Reason.DomCallback);
            }}
          >
            {progress ? (
              <Loader2 size={15} className="motion-safe:animate-spin" />
            ) : (
              <Send size={15} />
            )}
            {!shownCount
              ? t(($) => {
                  return $.chat.actions.send;
                })
              : t(
                  ($) => {
                    return $.chat.mail.batch.sendEmails;
                  },
                  { count: shownCount },
                )}
          </Button>
        )}
      </PanelFooter>
    </>
  );
}

/** Who a multi-email confirmation will reach, before anything is sent. */
function BatchConfirmationRecipients<Row extends MailDraftBatchRow>({
  mails,
}: {
  readonly mails: readonly Row[];
}) {
  const { t } = useTranslation();
  const shown = mails.slice(0, 3);
  const more = mails.length - shown.length;
  return (
    <ul className="min-w-0 space-y-1 rounded-lg bg-muted/50 px-3 py-2 text-xs text-muted-foreground">
      {shown.map((mail) => {
        return (
          <li key={mail.mailDraftId} className="truncate">
            <BatchConfirmationRecipient draft={mail.draft} />
          </li>
        );
      })}
      {more > 0 ? (
        <li>
          {t(
            ($) => {
              return $.chat.mail.batch.moreEmails;
            },
            { count: more },
          )}
        </li>
      ) : null}
    </ul>
  );
}

function BatchConfirmationRecipient({
  draft,
}: {
  readonly draft: MailReviewDraft | null;
}) {
  const summary = useBatchRecipientSummary(draft);
  return (
    <>
      <span className="text-foreground">{summary.text}</span>
      {draft?.subject ? ` · ${draft.subject}` : null}
    </>
  );
}

/**
 * A confirmed batch runs behind a closed dialog, so a long queue never blocks
 * the page. The footer's top edge fills as results arrive; nothing else moves.
 */
function BatchFooterProgress({
  done,
  total,
}: ReturnType<typeof batchSendProgress>) {
  const { t } = useTranslation();
  const label = t(
    ($) => {
      return $.chat.mail.batch.sendProgress;
    },
    { done, total },
  );
  return (
    <>
      <div
        role="progressbar"
        aria-label={label}
        aria-valuemin={0}
        aria-valuemax={total}
        aria-valuenow={done}
        aria-valuetext={label}
        className="absolute inset-x-0 -top-px h-0.5 overflow-hidden"
      >
        <div
          className="h-full w-[var(--mail-batch-progress)] bg-foreground motion-safe:transition-[width] motion-safe:duration-300 motion-safe:ease-out"
          style={
            {
              "--mail-batch-progress": `${String((done / total) * 100)}%`,
            } as CSSProperties
          }
        />
      </div>
      <span className="truncate text-xs text-muted-foreground">{label}</span>
    </>
  );
}

function BatchConfirmationHeading({
  sending,
  quantity,
  singleDraft,
  trash,
}: {
  readonly trash: boolean;
  readonly sending: boolean;
  readonly quantity: number;
  readonly singleDraft: MailReviewDraft | null | undefined;
}) {
  const { t } = useTranslation();
  return (
    <DialogHeader>
      <DialogTitle>
        {sending
          ? t(
              ($) => {
                return $.chat.mail.batch.sendTitle;
              },
              { count: quantity },
            )
          : t(
              ($) => {
                return $.chat.mail.batch.discardTitle;
              },
              { count: quantity },
            )}
      </DialogTitle>
      <DialogDescription className="break-words">
        {sending ? (
          singleDraft ? (
            <BatchRecipientLines draft={singleDraft} />
          ) : (
            t(($) => {
              return $.chat.mail.batch.separateEmails;
            })
          )
        ) : trash ? (
          t(($) => {
            return $.chat.mail.gmailTrashDescription;
          })
        ) : (
          t(
            ($) => {
              return $.chat.mail.manager.deleteDescription;
            },
            { quantity },
          )
        )}
      </DialogDescription>
    </DialogHeader>
  );
}

function MailDraftBatchConfirmation({
  signals,
  confirming,
  confirm,
}: BatchProps & {
  readonly confirming: boolean;
  readonly confirm: (
    viewSignal: AbortSignal,
    rootSignal: AbortSignal,
  ) => Promise<void>;
}) {
  const { t } = useTranslation();
  const pending = useGet(signals.pending$);
  const cancel = useSet(signals.cancel$);
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const busy = confirming;
  const sending = pending?.action === "send";
  const quantity = pending?.mails.length ?? 0;
  const trash =
    pending?.mails.some((row) => {
      return !!row.draft?.gmailReview;
    }) ?? false;
  const singleDraft = quantity === 1 ? pending?.mails[0]?.draft : undefined;
  return (
    <Dialog
      // The dialog only confirms. Once the queue starts it closes and progress
      // continues in the footer, so a long batch never blocks the page.
      open={pending !== null && !confirming}
      onOpenChange={(open, details) => {
        if (!open && busy) {
          details.cancel();
          return;
        }
        if (!open) {
          cancel();
        }
      }}
    >
      <DialogContent
        maxWidth="sm"
        showCloseButton={!busy}
        closeLabel={t(($) => {
          return $.chat.mail.manager.cancel;
        })}
        finalFocus={() => {
          // A confirmed queue disables the control that opened the dialog, so
          // focus moves to the batch panel instead of falling to the page.
          // The dialog renders inside that panel, so it is mounted here.
          return confirming ? mailDraftBatchPanelElement(signals.href) : true;
        }}
      >
        <BatchConfirmationHeading
          sending={sending}
          quantity={quantity}
          singleDraft={singleDraft}
          trash={trash}
        />
        {pending && sending && quantity > 1 ? (
          <BatchConfirmationRecipients mails={pending.mails} />
        ) : null}
        <DialogFooter>
          <Button
            type="button"
            variant="outline"
            disabled={busy}
            onClick={cancel}
          >
            {t(($) => {
              return $.chat.mail.manager.cancel;
            })}
          </Button>
          <Button
            type="button"
            variant={sending ? "default" : "destructive"}
            disabled={busy}
            onClick={() => {
              detach(confirm(viewSignal, rootSignal), Reason.DomCallback);
            }}
          >
            {busy ? (
              <Loader2
                size={16}
                className="animate-spin motion-reduce:animate-none"
              />
            ) : sending ? (
              <Send size={16} />
            ) : (
              <Trash size={16} />
            )}
            {sending
              ? t(($) => {
                  return $.chat.actions.send;
                })
              : trash &&
                  pending?.mails.every((row) => {
                    return !!row.draft?.gmailReview;
                  })
                ? t(($) => {
                    return $.chat.mail.gmailTrash;
                  })
                : t(($) => {
                    return $.chat.mail.batch.discard;
                  })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
