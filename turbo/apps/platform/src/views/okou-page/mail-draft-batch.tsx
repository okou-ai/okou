import { Collapsible } from "@base-ui/react/collapsible";
import type {
  MailDraft,
  MailDraftBatchMember,
} from "@okouai/api-contracts/contracts/mail";
import {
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
  Toggle,
  ToggleGroup,
} from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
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
  X,
} from "lucide-react";
import type { CSSProperties, ReactElement } from "react";
import type { Computed } from "ccstate";
import { useTranslation } from "react-i18next";

import type {
  MailDraftBatchRow,
  MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import type {
  MailConfirmation,
  MailResult,
  ThreadMailFilter,
} from "../../signals/chat-page/thread-mail.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { MailDraftStatusBadge } from "./mail-draft-card.tsx";
import {
  getMailDraftProviderUrl,
  MailDraftDetails,
  STANDALONE_ACTION_CLASS_NAME,
} from "./mail-draft-panel.tsx";

/** Focus ring that stays visible on a checked (primary-filled) box. */
const BATCH_CHECKBOX_CLASS_NAME =
  "focus-visible:ring-offset-2 focus-visible:ring-offset-background";

interface BatchProps {
  readonly signals: MailDraftBatchSignals;
}

interface PanelMember {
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
  const pending = useGet(signals.pending$);
  const knownMembers = useGet(signals.knownMembers$);
  const rows = useLoadable(signals.rows$);
  // Filters share the same row elements until the underlying mail data changes.
  const members = (rows.state === "hasData" ? rows.data : knownMembers).map(
    (member): PanelMember => {
      return {
        status: member.status,
        element: (
          <MailDraftBatchListRow
            key={member.mailDraftId}
            row$={signals.rowById.get(member.mailDraftId)!}
            resolved={"signals" in member ? member : undefined}
            signals={signals}
          />
        ),
      };
    },
  );
  const { t } = useTranslation();
  return (
    <section
      aria-label={signals.title}
      data-testid="mail-draft-batch-panel"
      data-chat-thread-container-id={signals.threadId}
      data-mail-draft-batch-panel={signals.href}
      tabIndex={-1}
      className="flex h-full w-full min-h-0 flex-col bg-background outline-none"
    >
      <header className="flex shrink-0 items-center gap-3 border-b border-border/60 px-4 py-3">
        <Mail size={18} className="shrink-0 text-muted-foreground" />
        <h1 className="min-w-0 flex-1 truncate text-sm font-semibold">
          {signals.title}
        </h1>
        {onClose && showCloseButton ? (
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            showTooltip
            disabled={pending?.confirmed === true}
            aria-label={t(($) => {
              return $.chat.mail.manager.close;
            })}
            onClick={onClose}
          >
            <X size={16} />
          </Button>
        ) : null}
      </header>
      <MailDraftBatchFilters signals={signals} members={members} />
      <MailDraftBatchSelection signals={signals} />
      <MailDraftBatchRows
        signals={signals}
        members={members}
        failed={rows.state === "hasError"}
      />
      <MailDraftBatchFooter signals={signals} standalone={!onClose} />
      <MailDraftBatchConfirmation signals={signals} />
    </section>
  );
}

function mailDraftBatchPanelElement(href: string): HTMLElement | undefined {
  return [
    ...document.querySelectorAll<HTMLElement>("[data-mail-draft-batch-panel]"),
  ].find((element) => {
    return element.dataset.mailDraftBatchPanel === href;
  });
}

function MailDraftBatchFilters({
  signals,
  members,
}: BatchProps & { readonly members: readonly PanelMember[] }) {
  const { t } = useTranslation();
  const filter = useGet(signals.filter$);
  const setFilter = useSet(signals.setFilter$);
  const filters: readonly { value: ThreadMailFilter; label: string }[] = [
    {
      value: "all",
      label: t(($) => {
        return $.chat.mail.manager.all;
      }),
    },
    {
      value: "draft",
      label: t(($) => {
        return $.chat.mail.manager.drafts;
      }),
    },
    {
      value: "sent",
      label: t(($) => {
        return $.chat.mail.manager.sent;
      }),
    },
  ];
  return (
    <ToggleGroup<ThreadMailFilter>
      aria-label={t(($) => {
        return $.chat.mail.manager.title;
      })}
      value={[filter]}
      onValueChange={(values) => {
        const next = values[0];
        if (next !== undefined) {
          setFilter(next);
        }
      }}
      className="shrink-0 gap-1 px-4 py-2"
    >
      {filters.map(({ value, label }) => {
        return (
          <Toggle
            key={value}
            value={value}
            variant="quiet"
            size="sm"
            aria-label={label}
          >
            {label}
            <span className="text-xs text-muted-foreground">
              {value === "all"
                ? signals.mailDraftIds.length
                : members.filter((row) => {
                    return row.status === value;
                  }).length}
            </span>
          </Toggle>
        );
      })}
    </ToggleGroup>
  );
}

function MailDraftBatchSelection({ signals }: BatchProps) {
  const { t } = useTranslation();
  const rows = useLastLoadable(signals.filtered$);
  const ready = useLastLoadable(signals.filteredDrafts$);
  const selected = useGet(signals.selected$);
  const expanded = useGet(signals.expanded$);
  const pending = useGet(signals.pending$);
  const selectAll = useSet(signals.selectAll$);
  const expandAll = useSet(signals.expandAll$);
  const signal = useGet(pageSignal$);
  const values = rows.state === "hasData" ? rows.data : [];
  const eligible = ready.state === "hasData" ? ready.data : [];
  const allSelected =
    eligible.length > 0 &&
    eligible.every((row) => {
      return selected.has(row.mailDraftId);
    });
  const someSelected = eligible.some((row) => {
    return selected.has(row.mailDraftId);
  });
  const allExpanded =
    values.length > 0 &&
    values.every((row) => {
      return expanded.has(row.mailDraftId);
    });
  if (rows.state === "loading") {
    // Hold the bar's height while the first rows load so nothing below shifts.
    return (
      <div
        aria-hidden="true"
        className="flex h-[42px] shrink-0 items-center gap-2 border-y border-border/60 px-4"
      >
        <Skeleton className="size-4 rounded-md" />
        <Skeleton className="h-3 w-32 rounded" />
      </div>
    );
  }
  if (values.length === 0) {
    return null;
  }
  const selectAllLabel = t(($) => {
    return $.chat.mail.batch.selectReady;
  });
  return (
    <div className="flex shrink-0 flex-wrap items-center gap-2 border-y border-border/60 px-4 py-1">
      {eligible.length > 0 ? (
        <>
          <Checkbox
            checked={allSelected}
            indeterminate={someSelected && !allSelected}
            disabled={pending !== null}
            className={BATCH_CHECKBOX_CLASS_NAME}
            aria-label={selectAllLabel}
            onCheckedChange={(checked) => {
              detach(selectAll(checked, signal), Reason.DomCallback);
            }}
          />
          <span className="text-xs text-muted-foreground">
            {selectAllLabel}
          </span>
        </>
      ) : null}
      <Button
        type="button"
        variant="quiet"
        size="sm"
        className="ml-auto"
        onClick={() => {
          detach(expandAll(!allExpanded, signal), Reason.DomCallback);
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
    </div>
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
  const matching =
    filter === "all"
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
    <div
      ref={rowsRef}
      data-testid="mail-draft-batch-scroll"
      className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-4"
    >
      {failed ? (
        <p className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.mail.manager.loadError;
          })}
        </p>
      ) : visible.length === 0 ? (
        <p className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return noDraftsLeft
              ? $.chat.mail.batch.noDrafts
              : $.chat.mail.manager.noMatches;
          })}
        </p>
      ) : (
        <div className="motion-safe:animate-mail-batch-content-in">
          {visible.map((member) => {
            return member.element;
          })}
        </div>
      )}
      {visible.length < matching.length ? (
        <div
          key={`${filter}-${String(limit)}`}
          ref={scrollEndRef}
          aria-hidden="true"
        />
      ) : null}
    </div>
  );
}

// Keep shared rows mounted across filters. A newly visible row can also use
// the full review's already-resolved value on its first render.
function MailDraftBatchListRow({
  signals,
  row$,
  resolved,
}: BatchProps & {
  readonly row$: Computed<Promise<MailDraftBatchRow | null>>;
  readonly resolved: MailDraftBatchRow | undefined;
}) {
  const current = useLastLoadable(row$);
  const row = current.state === "hasData" ? current.data : resolved;
  if (row === null) {
    return null;
  }
  return row ? (
    <MailDraftBatchEmail row={row} signals={signals} />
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
}

function useBatchEmailState(row: MailDraftBatchRow) {
  const attempt = useGet(row.signals.attempt$);
  const mutation = useLoadable(row.signals.mutation$);
  const outcome =
    mutation.state === "hasData" ? mutation.data?.outcome : undefined;
  const draft = row.draft;
  const discarded = draft?.status === "deleted" || outcome === "deleted";
  const sent = draft?.status === "sent";
  const settled = sent || discarded;
  const queued =
    !settled && (draft?.status === "queued" || outcome === "queued");
  const locked = settled || queued;
  const idle = attempt === "idle" && !locked;
  return {
    draft,
    discarded,
    sent,
    queued,
    unknown: !locked && attempt === "unknown",
    ready: row.ready && idle,
    discardable: row.discardable && idle,
    attempt,
    outcome,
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
  const { draft, sent, queued, discarded, unknown, attempt, outcome } = state;
  let label: string;
  let tone: BatchStatusTone;
  let busy = false;
  let queuedBadge = false;
  if (sent) {
    label = t(($) => {
      return $.chat.mail.status.sent;
    });
    tone = "sent";
  } else if (discarded) {
    label = t(($) => {
      return $.chat.mail.batch.discarded;
    });
    tone = "deleted";
  } else if (unknown) {
    label = t(($) => {
      return $.chat.mail.batch.unknown;
    });
    tone = "unknown";
  } else if (attempt === "deleting") {
    label = t(($) => {
      return $.chat.mail.batch.discarding;
    });
    tone = "deleted";
    busy = true;
  } else if (attempt === "sending" || draft?.status === "sending") {
    label = t(($) => {
      return $.chat.mail.status.sending;
    });
    tone = "sending";
    busy = true;
  } else if (queued) {
    label = t(($) => {
      return $.chat.mail.status.queued;
    });
    tone = "queued";
    queuedBadge = true;
  } else if (outcome === "failed") {
    label = t(($) => {
      return $.chat.mail.batch.failed;
    });
    tone = "failed";
  } else if (draft?.accessStatus === "reconnect") {
    label = t(($) => {
      return $.chat.mail.needReconnect;
    });
    tone = "reconnect";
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
        className="inline-flex max-w-full items-center gap-1 motion-safe:animate-mail-batch-status-in"
      >
        {busy ? (
          <Loader2
            aria-hidden="true"
            className="size-3 shrink-0 motion-safe:animate-spin"
          />
        ) : queuedBadge ? (
          <Clock aria-hidden="true" className="size-3 shrink-0" />
        ) : null}
        <span className="truncate" title={label}>
          {label}
        </span>
      </MailDraftStatusBadge>
    </span>
  );
}

/**
 * The collapsed row names its first recipient and counts the rest, like the
 * single email card. A first recipient that is only Cc or Bcc keeps its label.
 */
function useBatchRecipientSummary(draft: MailDraft | null) {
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
  state,
  expanded,
}: BatchEmailViewProps & { readonly expanded: boolean }) {
  const { t } = useTranslation();
  const selected = useGet(signals.selected$);
  const pending = useGet(signals.pending$);
  const select = useSet(signals.select$);
  const { ready, sent, discarded } = state;
  const { summary, subject, recipients, showSubject, accessibleTitle } =
    useBatchRowIdentity(row, state, signals.title);
  return (
    <div
      className={cn(
        "-mx-2 flex items-center gap-2 rounded-lg px-2 transition-colors",
        !discarded && "hover:bg-state-hover",
      )}
    >
      {sent || discarded ? (
        <span className="size-4 shrink-0" aria-hidden="true" />
      ) : (
        <Checkbox
          checked={ready && selected.has(row.mailDraftId)}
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
            select(row.mailDraftId, checked);
          }}
        />
      )}
      <Collapsible.Trigger
        disabled={discarded}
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
        <ChevronRight
          aria-hidden="true"
          className={cn(
            "size-4 shrink-0 text-muted-foreground motion-safe:transition-transform motion-safe:duration-200 motion-safe:ease-out",
            expanded && "rotate-90",
          )}
        />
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

function MailDraftBatchEmailActions({
  row,
  signals,
  state,
}: BatchEmailViewProps) {
  const { t } = useTranslation();
  const pending = useGet(signals.pending$);
  const prepare = useSet(signals.prepareRow$);
  const refresh = useSet(row.signals.reloadDraft$);
  const signal = useGet(pageSignal$);
  const { draft, unknown, discarded, sent, discardable, ready } = state;
  const providerUrl = draft ? getMailDraftProviderUrl(draft) : undefined;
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
          {t(($) => {
            return $.chat.mail.batch.discard;
          })}
        </Button>
      ) : null}
      <div className="ml-auto flex flex-wrap items-center justify-end gap-2">
        {unknown || draft?.status === "sending" ? (
          <Button type="button" variant="quiet" size="sm" onClick={refresh}>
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

function BatchRecipientLines({ draft }: { readonly draft: MailDraft }) {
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
  // A discarded row collapses with the content it had, not an unavailable notice.
  const draft = state.draft ?? (state.discarded ? row.snapshot : null);
  if (draft?.detailAvailable && draft.accessStatus !== "reconnect") {
    return (
      <MailDraftDetails
        close={undefined}
        compactHeader={<BatchMessageHeader draft={draft} />}
        draft={draft}
        signals={row.signals}
      />
    );
  }
  return <BatchUnavailableDetails draft={draft} readFailed={row.readFailed} />;
}

function MailDraftBatchEmail({ row, signals }: BatchEmailProps) {
  const { t } = useTranslation();
  const expanded = useGet(signals.expanded$).has(row.mailDraftId);
  const expand = useSet(signals.expand$);
  const state = useBatchEmailState(row);
  // Discarding closes the row through the same height transition.
  const open = expanded && !state.discarded;
  return (
    <Collapsible.Root
      open={open}
      onOpenChange={(open) => {
        expand(row.mailDraftId, open);
      }}
      data-testid="mail-draft-batch-row"
      data-mail-draft-id={row.mailDraftId}
      className="border-b border-border/60 py-1.5 last:border-b-0"
    >
      <MailDraftBatchEmailHeader
        row={row}
        signals={signals}
        state={state}
        expanded={open}
      />
      {state.unknown ? (
        <p className="pb-2 pl-14 pr-2 pt-0.5 text-xs text-muted-foreground">
          {t(($) => {
            return $.chat.mail.batch.unknownDescription;
          })}
        </p>
      ) : null}
      {/* Base UI measures the panel and keeps its content mounted until the
          close transition ends. Reduced motion opens and closes in one step. */}
      <Collapsible.Panel className="h-[var(--collapsible-panel-height)] overflow-hidden data-starting-style:h-0 data-ending-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out">
        <div className="pb-2 sm:pl-14">
          <MailDraftBatchEmailDetails row={row} state={state} />
          {!state.discarded ? (
            <MailDraftBatchEmailActions
              row={row}
              signals={signals}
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
  readonly draft: MailDraft | null;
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

function MailDraftBatchResult({ result }: { readonly result: MailResult }) {
  const { t } = useTranslation();
  const clean =
    result.failed === 0 &&
    result.awaitingConfirmation === 0 &&
    result.notStarted === 0;
  const summary =
    result.queued > 0 &&
    result.notStarted === 0 &&
    result.awaitingConfirmation === 0
      ? result.failed > 0
        ? t(
            ($) => {
              return $.chat.mail.manager.resultQueuedFailed;
            },
            {
              succeeded: result.succeeded,
              queued: result.queued,
              failed: result.failed,
            },
          )
        : result.succeeded > 0
          ? t(
              ($) => {
                return $.chat.mail.manager.resultQueued;
              },
              {
                succeeded: result.succeeded,
                queued: result.queued,
              },
            )
          : t(
              ($) => {
                return $.chat.mail.manager.resultQueuedOnly;
              },
              { queued: result.queued },
            )
      : result.notStarted > 0
        ? result.awaitingConfirmation > 0
          ? t(
              ($) => {
                return $.chat.mail.manager.resultStoppedAwaiting;
              },
              {
                succeeded: result.succeeded,
                failed: result.failed,
                awaitingConfirmation: result.awaitingConfirmation,
                remaining: result.notStarted,
              },
            )
          : result.failed > 0
            ? t(
                ($) => {
                  return $.chat.mail.manager.resultStoppedFailed;
                },
                {
                  succeeded: result.succeeded,
                  failed: result.failed,
                  remaining: result.notStarted,
                },
              )
            : t(
                ($) => {
                  return $.chat.mail.manager.resultStopped;
                },
                {
                  succeeded: result.succeeded,
                  remaining: result.notStarted,
                },
              )
        : result.awaitingConfirmation > 0
          ? t(
              ($) => {
                return $.chat.mail.manager.resultAwaiting;
              },
              {
                succeeded: result.succeeded,
                failed: result.failed,
                awaitingConfirmation: result.awaitingConfirmation,
              },
            )
          : t(
              ($) => {
                return $.chat.mail.manager.result;
              },
              { succeeded: result.succeeded, failed: result.failed },
            );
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
      <span className="min-w-0 truncate">{summary}</span>
    </span>
  );
}

function MailDraftBatchFooter({
  signals,
  standalone,
}: BatchProps & { readonly standalone: boolean }) {
  const { t } = useTranslation();
  // Last-value reads: a recount after each send result keeps showing the
  // previous count instead of flashing a placeholder.
  const selected = useLastLoadable(signals.selectedDrafts$);
  const rows = useLastLoadable(signals.rows$);
  const pending = useGet(signals.pending$);
  const result = useGet(signals.result$);
  const prepare = useSet(signals.prepare$);
  const signal = useGet(pageSignal$);
  const count = selected.state === "hasData" ? selected.data.length : null;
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
  const sending = pending?.confirmed === true && pending.action === "send";
  const progress = sending ? batchSendProgress(pending, result) : null;
  // While the queue runs, the action keeps the count that was confirmed.
  const shownCount = progress ? progress.total : count;
  let status;
  if (progress) {
    status = <BatchFooterProgress {...progress} />;
  } else if (result && pending === null) {
    status = <MailDraftBatchResult result={result} />;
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
    <footer className="relative flex min-h-[57px] shrink-0 flex-wrap items-center justify-end gap-2 border-t border-border/60 px-4 py-3">
      <div className="mr-auto flex min-w-0 items-center">{status}</div>
      {noDrafts ? null : (
        <Button
          type="button"
          size="sm"
          className={standalone ? STANDALONE_ACTION_CLASS_NAME : undefined}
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
    </footer>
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
  readonly draft: MailDraft | null;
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
}: {
  readonly sending: boolean;
  readonly quantity: number;
  readonly singleDraft: MailDraft | null | undefined;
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

function MailDraftBatchConfirmation({ signals }: BatchProps) {
  const { t } = useTranslation();
  const pending = useGet(signals.pending$);
  const cancel = useSet(signals.cancel$);
  const [confirmation, confirm] = useLoadableSet(signals.confirm$);
  const signal = useGet(pageSignal$);
  const busy = confirmation.state === "loading" || pending?.confirmed === true;
  const sending = pending?.action === "send";
  const quantity = pending?.mails.length ?? 0;
  const singleDraft = quantity === 1 ? pending?.mails[0]?.draft : undefined;
  const confirmed = pending?.confirmed === true;
  return (
    <Dialog
      // The dialog only confirms. Once the queue starts it closes and progress
      // continues in the footer, so a long batch never blocks the page.
      open={pending !== null && !confirmed}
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
          return confirmed ? mailDraftBatchPanelElement(signals.href) : true;
        }}
      >
        <BatchConfirmationHeading
          sending={sending}
          quantity={quantity}
          singleDraft={singleDraft}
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
              detach(confirm(signal), Reason.DomCallback);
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
              : t(($) => {
                  return $.chat.mail.batch.discard;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
