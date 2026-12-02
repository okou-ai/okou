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
  ChevronRight,
  ExternalLink,
  Loader2,
  Mail,
  Send,
  Trash,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  MailDraftBatchRow,
  MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import type { ThreadMailFilter } from "../../signals/chat-page/thread-mail.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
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
        <span className="text-xs text-muted-foreground">
          {signals.mailDraftIds.length}
        </span>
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
  const values = rows.state === "hasData" ? rows.data : [];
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
        return $.chat.mail.manager.draft;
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
      className="shrink-0 gap-1 px-4 py-3"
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
              {
                values.filter((row) => {
                  return value === "all" || row.status === value;
                }).length
              }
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
  return (
    <div className="flex shrink-0 flex-wrap items-center gap-2 border-y border-border/60 px-4 py-2">
      <Checkbox
        checked={allSelected}
        indeterminate={someSelected && !allSelected}
        disabled={pending !== null || eligible.length === 0}
        aria-label={t(($) => {
          return $.chat.mail.batch.selectReady;
        })}
        onCheckedChange={(checked) => {
          detach(selectAll(checked, signal), Reason.DomCallback);
        }}
      />
      <span className="text-xs text-muted-foreground">
        {t(($) => {
          return $.chat.mail.batch.selectReady;
        })}
      </span>
      <Button
        type="button"
        variant="quiet"
        size="sm"
        className="ml-auto"
        disabled={values.length === 0}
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
  const rows = useLastLoadable(signals.filtered$);
  return (
    <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-4">
      {rows.state === "loading" ? (
        <div aria-busy="true" className="space-y-3 py-4">
          {signals.mailDraftIds.map((id) => {
            return <Skeleton key={id} className="h-24 w-full rounded-lg" />;
          })}
        </div>
      ) : rows.state === "hasError" ? (
        <p className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.mail.manager.loadError;
          })}
        </p>
      ) : rows.data.length === 0 ? (
        <p className="py-4 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.mail.manager.noMatches;
          })}
        </p>
      ) : (
        rows.data.map((row) => {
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
  let status = t(($) => {
    return $.chat.mail.status.draft;
  });
  if (sent) {
    status = t(($) => {
      return $.chat.mail.status.sent;
    });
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
  }
  return (
    <span
      className="mt-1 max-w-[40%] rounded-md bg-muted px-2 py-1 text-xs text-muted-foreground"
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
  const { draft, ready } = state;
  const subject =
    draft?.subject ||
    t(($) => {
      return $.chat.mail.noSubject;
    });
  return (
    <div className="flex items-start gap-2">
      <Checkbox
        checked={ready && selected.has(row.mailDraftId)}
        disabled={!ready || pending !== null}
        aria-label={t(
          ($) => {
            return $.chat.mail.batch.selectEmail;
          },
          { subject },
        )}
        onCheckedChange={(checked) => {
          select(row.mailDraftId, checked);
        }}
        className="mt-2"
      />
      <Collapsible.Trigger
        render={<Button variant="quiet" />}
        aria-label={
          expanded
            ? t(
                ($) => {
                  return $.chat.mail.batch.collapseEmail;
                },
                { subject },
              )
            : t(
                ($) => {
                  return $.chat.mail.batch.expandEmail;
                },
                { subject },
              )
        }
        className="h-auto min-w-0 flex-1 justify-start gap-2 px-2 py-1 text-left"
      >
        {expanded ? (
          <ChevronDown size={15} className="shrink-0" />
        ) : (
          <ChevronRight size={15} className="shrink-0" />
        )}
        <span className="min-w-0 flex-1">
          <span className="block truncate text-sm font-medium">{subject}</span>
          {draft ? (
            <span className="mt-1 block truncate text-xs font-normal text-muted-foreground">
              {draft.provider === "gmail"
                ? t(($) => {
                    return $.works.email.sourceGmail;
                  })
                : t(($) => {
                    return $.works.email.sourceOutlook;
                  })}
              {" · "}
              {draft.from}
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
    <div className="mt-2 flex flex-wrap items-center justify-end gap-2">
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
        <>
          <Button
            type="button"
            variant="quiet"
            size="sm"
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
          <Button
            type="button"
            size="sm"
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
        </>
      ) : null}
    </div>
  );
}

function MailDraftBatchEmailDetails({
  row,
  state,
  expanded,
}: {
  readonly row: MailDraftBatchRow;
  readonly state: BatchEmailState;
  readonly expanded: boolean;
}) {
  const { draft, discarded } = state;
  if (!expanded || discarded) {
    return null;
  }
  if (draft?.detailAvailable && draft.accessStatus !== "reconnect") {
    return (
      <MailDraftDetails close={undefined} draft={draft} signals={row.signals} />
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
      className="border-b border-border/60 py-3 last:border-b-0"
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
      <MailDraftBatchEmailActions row={row} signals={signals} state={state} />
      <Collapsible.Panel>
        <MailDraftBatchEmailDetails
          row={row}
          state={state}
          expanded={expanded}
        />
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
  const count = selected.state === "hasData" ? selected.data.length : 0;
  const readyCount =
    rows.state === "hasData"
      ? rows.data.filter((row) => {
          return row.status === "draft" && row.ready;
        }).length
      : 0;
  const allSelected = count > 0 && count === readyCount;
  return (
    <footer className="flex shrink-0 flex-wrap items-center justify-end gap-2 border-t border-border/60 px-4 py-3">
      <span className="mr-auto text-xs text-muted-foreground">
        {t(
          ($) => {
            return $.chat.mail.manager.selected;
          },
          { quantity: count },
        )}
      </span>
      <Button
        type="button"
        size="sm"
        disabled={pending !== null || count === 0}
        onClick={() => {
          detach(prepare("send", signal), Reason.DomCallback);
        }}
      >
        <Send size={15} />
        {allSelected
          ? t(
              ($) => {
                return $.chat.mail.batch.sendAllReady;
              },
              { quantity: count },
            )
          : t(
              ($) => {
                return $.chat.mail.batch.sendSelected;
              },
              { quantity: count },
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
                  { quantity },
                )
              : t(
                  ($) => {
                    return $.chat.mail.batch.discardTitle;
                  },
                  { quantity },
                )}
          </DialogTitle>
          <DialogDescription>
            {sending
              ? t(
                  ($) => {
                    return $.chat.mail.manager.sendDescription;
                  },
                  { quantity },
                )
              : t(
                  ($) => {
                    return $.chat.mail.manager.deleteDescription;
                  },
                  { quantity },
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
