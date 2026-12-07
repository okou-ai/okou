import { Collapsible } from "@base-ui/react/collapsible";
import type { MailDraft } from "@okouai/api-contracts/contracts/mail";
import {
  Button,
  buttonVariants,
  Checkbox,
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
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ExternalLink,
  Loader2,
  Mail,
  Send,
  Trash,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  MAIL_DRAFT_BATCH_PAGE_SIZE,
  type MailDraftBatchRow,
  type MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import type { ThreadMailFilter } from "../../signals/chat-page/thread-mail.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { MailDraftStatusBadge } from "./mail-draft-card.tsx";
import {
  getMailDraftProviderUrl,
  MailDraftDetails,
} from "./mail-draft-panel.tsx";

interface BatchProps {
  readonly signals: MailDraftBatchSignals;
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
  const { t } = useTranslation();
  return (
    <section
      aria-label={signals.title}
      data-testid="mail-draft-batch-panel"
      data-chat-thread-container-id={signals.threadId}
      className="flex h-full w-full min-h-0 flex-col bg-background"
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
      <MailDraftBatchFilters signals={signals} />
      <MailDraftBatchSelection signals={signals} />
      <MailDraftBatchRows signals={signals} />
      <MailDraftBatchFooter signals={signals} />
      <MailDraftBatchConfirmation signals={signals} />
    </section>
  );
}

function MailDraftBatchFilters({ signals }: BatchProps) {
  const { t } = useTranslation();
  const filter = useGet(signals.filter$);
  const setFilter = useSet(signals.setFilter$);
  const rows = useLastLoadable(signals.rows$);
  const values = rows.state === "hasData" ? rows.data : undefined;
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
                : (values?.filter((row) => {
                    return row.status === value;
                  }).length ?? "–")}
            </span>
          </Toggle>
        );
      })}
    </ToggleGroup>
  );
}

function MailDraftBatchSelection({ signals }: BatchProps) {
  const { t } = useTranslation();
  const rows = useLoadable(signals.filtered$);
  const ready = useLoadable(signals.filteredDrafts$);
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

function MailDraftBatchRows({ signals }: BatchProps) {
  const { t } = useTranslation();
  const page = useLastLoadable(signals.page$);
  const setPage = useSet(signals.setPage$);
  const data = page.state === "hasData" ? page.data : null;
  const allRows = useLastLoadable(signals.rows$);
  const filter = useGet(signals.filter$);
  const noDraftsLeft =
    filter === "draft" &&
    allRows.state === "hasData" &&
    allRows.data.every((row) => {
      return row.status === "sent" || row.status === "deleted";
    });
  return (
    <>
      <div
        key={`${filter}-${data?.index ?? 0}`}
        className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-4"
      >
        {page.state === "loading" ? (
          <div aria-busy="true" className="space-y-3 py-4">
            {signals.mailDraftIds
              .slice(0, MAIL_DRAFT_BATCH_PAGE_SIZE)
              .map((id) => {
                return <Skeleton key={id} className="h-24 w-full rounded-lg" />;
              })}
          </div>
        ) : page.state === "hasError" ? (
          <p className="py-4 text-sm text-muted-foreground">
            {t(($) => {
              return $.chat.mail.manager.loadError;
            })}
          </p>
        ) : page.data.rows.length === 0 ? (
          <p className="py-4 text-sm text-muted-foreground">
            {t(($) => {
              return noDraftsLeft
                ? $.chat.mail.batch.noDrafts
                : $.chat.mail.manager.noMatches;
            })}
          </p>
        ) : (
          page.data.rows.map((row) => {
            return (
              <MailDraftBatchEmail
                key={row.mailDraftId}
                row={row}
                signals={signals}
              />
            );
          })
        )}
      </div>
      {data && data.total > MAIL_DRAFT_BATCH_PAGE_SIZE ? (
        <div className="flex shrink-0 items-center justify-end gap-2 border-t border-border/60 px-4 py-1">
          <span
            aria-live="polite"
            className="text-xs tabular-nums text-muted-foreground"
          >
            {data.start + 1}–{data.start + data.rows.length} / {data.total}
          </span>
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            showTooltip
            aria-label={t(($) => {
              return $.chat.taskChips.shelf.previousPage;
            })}
            disabled={data.index === 0}
            onClick={() => {
              setPage(data.index - 1);
            }}
          >
            <ChevronLeft size={16} />
          </Button>
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            showTooltip
            aria-label={t(($) => {
              return $.chat.taskChips.shelf.nextPage;
            })}
            disabled={data.start + data.rows.length === data.total}
            onClick={() => {
              setPage(data.index + 1);
            }}
          >
            <ChevronRight size={16} />
          </Button>
        </div>
      ) : null}
    </>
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
  const unknown = !sent && !discarded && attempt === "unknown";
  const ready = row.ready && attempt === "idle" && !sent && !discarded;
  const discardable =
    row.discardable && attempt === "idle" && !sent && !discarded;
  return {
    draft,
    discarded,
    sent,
    unknown,
    ready,
    discardable,
    attempt,
    outcome,
  };
}

type BatchEmailState = ReturnType<typeof useBatchEmailState>;

interface BatchEmailViewProps extends BatchEmailProps {
  readonly state: BatchEmailState;
}

function MailDraftBatchEmailStatus({
  row,
  state,
}: {
  readonly row: MailDraftBatchRow;
  readonly state: BatchEmailState;
}) {
  const { t } = useTranslation();
  const { draft, sent, discarded, unknown, attempt, outcome } = state;
  let status: string;
  if (sent) {
    return (
      <span className="flex min-w-0 max-w-[40%]" role="status">
        <MailDraftStatusBadge status="sent">
          {t(($) => {
            return $.chat.mail.status.sent;
          })}
        </MailDraftStatusBadge>
      </span>
    );
  } else if (discarded) {
    status = t(($) => {
      return $.chat.mail.batch.discarded;
    });
  } else if (unknown) {
    status = t(($) => {
      return $.chat.mail.batch.unknown;
    });
  } else if (attempt === "deleting") {
    status = t(($) => {
      return $.chat.mail.batch.discarding;
    });
  } else if (attempt === "sending" || draft?.status === "sending") {
    status = t(($) => {
      return $.chat.mail.status.sending;
    });
  } else if (outcome === "failed") {
    status = t(($) => {
      return $.chat.mail.batch.failed;
    });
  } else if (draft?.accessStatus === "reconnect") {
    status = t(($) => {
      return $.chat.mail.needReconnect;
    });
  } else if (row.readFailed) {
    status = t(($) => {
      return $.chat.mail.manager.loadError;
    });
  } else if (!draft) {
    status = t(($) => {
      return $.chat.mail.unavailable;
    });
  } else {
    return null;
  }
  return (
    <span
      className="max-w-[40%] rounded-full bg-muted px-2 py-1 text-xs text-muted-foreground"
      role="status"
    >
      {status}
    </span>
  );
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
  const { draft, ready, sent, discarded } = state;
  const subject =
    draft?.subject ||
    t(($) => {
      return $.chat.mail.noSubject;
    });
  const recipients = draft
    ? [...draft.to, ...draft.cc, ...draft.bcc].join(", ")
    : "";
  const rowTitle = recipients || subject;
  const accessibleTitle =
    recipients && subject !== signals.title
      ? `${rowTitle} · ${subject}`
      : rowTitle;
  return (
    <div className="flex items-center gap-2">
      {sent || discarded ? (
        <span className="size-4 shrink-0" aria-hidden="true" />
      ) : (
        <Checkbox
          checked={ready && selected.has(row.mailDraftId)}
          disabled={!ready || pending !== null}
          aria-description={recipients || undefined}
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
        render={<Button variant="quiet" />}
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
        className="h-auto min-h-9 min-w-0 flex-1 justify-start gap-2 px-2 py-1 text-left text-foreground"
      >
        {expanded ? (
          <ChevronDown size={15} className="shrink-0" />
        ) : (
          <ChevronRight size={15} className="shrink-0" />
        )}
        <span className="min-w-0 flex-1">
          <span
            className={
              expanded
                ? "block break-words text-sm font-medium whitespace-normal"
                : "block truncate text-sm font-medium"
            }
          >
            {rowTitle}
          </span>
          {recipients && subject !== signals.title ? (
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
      {!sent && !discarded ? (
        <Button
          type="button"
          variant="quiet"
          size="sm"
          className="text-destructive hover:text-destructive"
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
            className={buttonVariants({ variant: "outline", size: "sm" })}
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
        {!sent && !discarded ? (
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
  const { draft } = state;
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
  return (
    <Collapsible.Root
      open={expanded}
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
        expanded={expanded}
      />
      {state.unknown ? (
        <p className="px-2 py-2 text-xs text-muted-foreground">
          {t(($) => {
            return $.chat.mail.batch.unknownDescription;
          })}
        </p>
      ) : null}
      <Collapsible.Panel>
        {expanded && !state.discarded ? (
          <div className="pb-2 pl-14">
            <MailDraftBatchEmailDetails row={row} state={state} />
            <MailDraftBatchEmailActions
              row={row}
              signals={signals}
              state={state}
            />
          </div>
        ) : null}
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
    <p className="px-2 py-3 text-sm text-muted-foreground">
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

function MailDraftBatchFooter({ signals }: BatchProps) {
  const { t } = useTranslation();
  const selected = useLoadable(signals.selectedDrafts$);
  const rows = useLoadable(signals.rows$);
  const pending = useGet(signals.pending$);
  const prepare = useSet(signals.prepare$);
  const signal = useGet(pageSignal$);
  const count = selected.state === "hasData" ? selected.data.length : null;
  if (
    rows.state === "hasData" &&
    rows.data.every((row) => {
      return row.status !== "draft" && row.status !== "sending";
    })
  ) {
    return null;
  }
  return (
    <footer className="flex shrink-0 flex-wrap items-center justify-end gap-2 border-t border-border/60 px-4 py-3">
      <span className="mr-auto text-xs text-muted-foreground">
        {count === null ? (
          <Skeleton className="h-4 w-16" />
        ) : (
          t(
            ($) => {
              return $.chat.mail.manager.selected;
            },
            { quantity: count },
          )
        )}
      </span>
      <Button
        type="button"
        size="sm"
        disabled={pending !== null || !count}
        onClick={() => {
          detach(prepare("send", signal), Reason.DomCallback);
        }}
      >
        <Send size={15} />
        {!count
          ? t(($) => {
              return $.chat.actions.send;
            })
          : t(
              ($) => {
                return $.chat.mail.batch.sendEmails;
              },
              { count },
            )}
      </Button>
    </footer>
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
  return (
    <Dialog
      open={pending !== null}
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
      >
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
                  { quantity },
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
