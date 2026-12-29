import { pageSignal$ } from "../../signals/page-signal.ts";
import { useClosePanel } from "./use-panel-actions.ts";
import type { ThreadMailSignals } from "../../signals/chat-page/thread-mail.ts";
import { GmailSendReview } from "./gmail-send-review.tsx";
import type { ThreadMailSummary } from "@okouai/api-contracts/contracts/mail";
import {
  Panel,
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
  Input,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ComponentProps } from "react";
import { ChevronRight, Loader2, Mail, Search, Send, Trash } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import {
  navigateThreadMail$,
  openThreadMailList$,
} from "../../signals/chat-page/panel-coordinator.ts";
import {
  threadMailParams,
  type ThreadMailDestination,
} from "../../signals/chat-page/thread-mail-location.ts";
import { panelSearchParams$, panelHref$ } from "../../signals/route.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { MailFilters, MailResultText } from "./mail-list-controls.tsx";
import { ChatPanelEmptyState } from "./chat-panel-empty-state.tsx";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";
import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { emptyMailImg } from "./platform-assets.ts";

export function ThreadMailLink({
  thread,
  destination,
  disabled = false,
  className,
  ...props
}: Omit<ComponentProps<"a">, "href" | "onClick"> & {
  readonly thread: { threadId: string };
  readonly destination: ThreadMailDestination;
  readonly disabled?: boolean;
}) {
  const href = useGet(panelHref$);
  const view = useViewSignal();
  const page = useGet(pageSignal$);
  const navigate = useSet(navigateThreadMail$);
  const params = threadMailParams(
    useGet(panelSearchParams$),
    thread.threadId,
    destination,
  );
  return (
    <a
      {...props}
      href={href(params)}
      aria-disabled={disabled || undefined}
      tabIndex={disabled ? -1 : props.tabIndex}
      className={cn(className, disabled && "pointer-events-none opacity-50")}
      onClick={(event) => {
        if (disabled || view.aborted) {
          event.preventDefault();
          return;
        }
        if (shouldHandleLinkClick(event)) {
          // Only plain activation updates this page; modified links retain
          // their native destination and browsing context.
          event.preventDefault();
          navigate(thread.threadId, destination, page);
        }
      }}
    />
  );
}

export function ThreadMailButton({
  thread,
  largeTarget = false,
}: {
  thread: ChatPanelSignals;
  largeTarget?: boolean;
}) {
  const exists = useGet(thread.threadExists$);
  const open = useSet(openThreadMailList$);
  const page = useGet(pageSignal$);
  const { t } = useTranslation();
  return exists ? (
    <ChatHeaderIconButton
      id={`mail-trigger-${thread.threadId}`}
      thread={thread}
      icon={<Mail size={18} />}
      label={t(($) => {
        return $.chat.mail.manager.open;
      })}
      largeTarget={largeTarget}
      usage={{
        kind: "action",
        onClick: () => {
          open(thread.threadId, page);
        },
      }}
    />
  ) : null;
}
type MailOwner = { threadId: string; mail: ThreadMailSignals };
export function MailListPanel({ thread }: { thread: MailOwner }) {
  const { t } = useTranslation();
  const close = useClosePanel(thread.mail.close$);
  const pending = useGet(thread.mail.pending$);
  return (
    <Panel
      aria-label={t(($) => {
        return $.chat.mail.manager.title;
      })}
      onKeyDown={(event) => {
        if (event.key === "Escape" && !event.defaultPrevented && !pending) {
          close();
        }
      }}
    >
      <ThreadMailList thread={thread} />
      <ThreadMailConfirmation thread={thread} />
    </Panel>
  );
}
function ThreadMailList({ thread }: { readonly thread: MailOwner }) {
  return (
    <>
      <ThreadMailHeader thread={thread} />
      <ThreadMailSelection thread={thread} />
      <ThreadMailRows thread={thread} />
      <ThreadMailFooter thread={thread} />
    </>
  );
}

function ThreadMailHeader({ thread }: { readonly thread: MailOwner }) {
  const { t } = useTranslation();
  const manager = thread.mail;
  const close = useClosePanel(manager.close$);
  const mails = useLastLoadable(manager.mails$);
  const query = useGet(manager.query$);
  const setQuery = useSet(manager.setQuery$);
  // The first list stands in as a skeleton; later reloads keep the last list.
  const loading = mails.state === "loading";
  // Search and filters have nothing to act on until the chat has an email.
  const empty = mails.state === "hasData" && mails.data.length === 0;
  return (
    <>
      <ThreadPanelHeader
        onClose={close}
        icon={<Mail size={18} className="shrink-0 text-muted-foreground" />}
        title={t(($) => {
          return $.chat.mail.manager.title;
        })}
        count={mails.state === "hasData" ? mails.data.length : undefined}
        closeLabel={t(($) => {
          return $.chat.mail.manager.close;
        })}
      />
      {!empty && (
        <div className="shrink-0 space-y-3 border-b border-border/60 p-4">
          {loading ? (
            <ThreadMailHeaderSkeleton />
          ) : (
            <>
              <div className="relative">
                <Search
                  size={15}
                  className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-muted-foreground"
                />
                <Input
                  value={query}
                  onChange={(event) => {
                    setQuery(event.target.value);
                  }}
                  className="pl-9"
                  aria-label={t(($) => {
                    return $.chat.mail.manager.search;
                  })}
                  placeholder={t(($) => {
                    return $.chat.mail.manager.search;
                  })}
                />
              </div>
              <ThreadMailFilters thread={thread} />
            </>
          )}
        </div>
      )}
    </>
  );
}

/** Search and filter placeholders until the first list answers. */
function ThreadMailHeaderSkeleton() {
  return (
    <div aria-hidden="true" className="space-y-3">
      <Skeleton className="h-9 w-full rounded-md" />
      <div className="flex gap-1">
        {[0, 1, 2].map((filter) => {
          return <Skeleton key={filter} className="h-7 w-14 rounded-md" />;
        })}
      </div>
    </div>
  );
}

function ThreadMailFilters({ thread }: { readonly thread: MailOwner }) {
  const mails = useLastLoadable(thread.mail.mails$);
  return (
    <MailFilters
      signals={thread.mail}
      rows={mails.state === "hasData" ? mails.data : []}
    />
  );
}

function ThreadMailSelection({ thread }: { readonly thread: MailOwner }) {
  const { t } = useTranslation();
  const filtered = useLastLoadable(thread.mail.filteredDrafts$);
  const selected = useGet(thread.mail.selected$);
  const pending = useGet(thread.mail.pending$);
  const selectAll = useSet(thread.mail.selectAll$);
  const signal = useViewSignal();
  const rows = filtered.state === "hasData" ? filtered.data : [];
  const allSelected = rows.every((mail) => {
    return selected.has(mail.mailDraftId);
  });
  const someSelected = rows.some((mail) => {
    return selected.has(mail.mailDraftId);
  });
  if (rows.length === 0) {
    return null;
  }
  return (
    <div className="flex shrink-0 items-center gap-3 border-b border-border/60 px-4 py-3">
      <Checkbox
        id={`mail-select-all-${thread.threadId}`}
        checked={allSelected}
        indeterminate={someSelected && !allSelected}
        disabled={pending !== null}
        onCheckedChange={(checked) => {
          detach(selectAll(checked, signal), Reason.DomCallback);
        }}
      />
      <label
        htmlFor={`mail-select-all-${thread.threadId}`}
        className="cursor-default text-xs text-muted-foreground"
      >
        {t(($) => {
          return $.chat.mail.manager.selectAll;
        })}
      </label>
      <span className="ml-auto text-xs text-muted-foreground">
        {t(
          ($) => {
            return $.chat.mail.manager.selected;
          },
          { quantity: selected.size },
        )}
      </span>
    </div>
  );
}

function ThreadMailRows({ thread }: { readonly thread: MailOwner }) {
  const { t } = useTranslation();
  const mails = useLastLoadable(thread.mail.mails$);
  const filtered = useLastLoadable(thread.mail.filtered$);
  const listRef = useSet(thread.mail.listRef$);
  const rows = filtered.state === "hasData" ? filtered.data : [];
  const showSelection = rows.some((mail) => {
    return mail.status === "draft" && !mail.gmailReview;
  });
  return (
    <PanelBody
      ref={filtered.state === "hasData" ? listRef : undefined}
      className="overscroll-contain px-2 py-3"
      contentClassName={
        mails.state === "hasData" && mails.data.length === 0
          ? "grid"
          : undefined
      }
    >
      {filtered.state === "hasError" ? (
        <div
          className="space-y-3 p-8 text-center text-sm text-muted-foreground"
          role="alert"
        >
          <p>
            {t(($) => {
              return $.chat.mail.manager.loadError;
            })}
          </p>
        </div>
      ) : filtered.state === "loading" ? (
        <ThreadMailRowsSkeleton />
      ) : mails.state === "hasData" && mails.data.length === 0 ? (
        <ChatPanelEmptyState
          image={emptyMailImg}
          title={t(($) => {
            return $.chat.mail.manager.emptyTitle;
          })}
          description={t(($) => {
            return $.chat.mail.manager.emptyDescription;
          })}
          className="min-h-full justify-center px-6"
        />
      ) : rows.length === 0 ? (
        <p className="p-8 text-center text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.mail.manager.noMatches;
          })}
        </p>
      ) : (
        rows.map((mail) => {
          return (
            <ThreadMailRow
              key={mail.mailDraftId}
              thread={thread}
              mail={mail}
              showSelection={showSelection}
            />
          );
        })
      )}
    </PanelBody>
  );
}

function ThreadMailRowsSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.chat.mail.manager.loading;
      })}
    >
      {[0, 1, 2].map((row) => {
        return (
          <div
            key={row}
            aria-hidden="true"
            className="flex items-center gap-1 border-b border-border/40 last:border-b-0"
          >
            <Skeleton className="ml-2 h-4 w-4 shrink-0 rounded-md" />
            <div className="flex min-w-0 flex-1 items-center gap-3 px-2 py-3">
              <div className="min-w-0 flex-1 space-y-1">
                <Skeleton className="h-5 w-3/4" />
                <Skeleton className="h-4 w-1/2" />
              </div>
              <Skeleton className="h-6 w-12 shrink-0 rounded-md" />
              <Skeleton className="h-4 w-4 shrink-0" />
            </div>
          </div>
        );
      })}
    </div>
  );
}

function ThreadMailFooter({ thread }: { readonly thread: MailOwner }) {
  const { t } = useTranslation();
  const drafts = useLastLoadable(thread.mail.selectedMails$);
  const readyDrafts = useLastLoadable(thread.mail.selectedDrafts$);
  const filtered = useLastLoadable(thread.mail.filtered$);
  const pending = useGet(thread.mail.pending$);
  const result = useGet(thread.mail.result$);
  const prepare = useSet(thread.mail.prepare$);
  const signal = useViewSignal();
  const draftCount = drafts.state === "hasData" ? drafts.data.length : 0;
  const resultText = result ? (
    <MailResultText result={result} />
  ) : (
    t(($) => {
      return $.chat.mail.manager.draftOnly;
    })
  );

  if (
    draftCount === 0 ||
    filtered.state !== "hasData" ||
    !filtered.data.some((mail) => {
      return mail.status === "draft" && !mail.gmailReview;
    })
  ) {
    return result && (result.awaitingConfirmation > 0 || result.queued > 0) ? (
      <p
        role="status"
        className="border-t border-border/60 p-4 text-xs text-muted-foreground"
      >
        {resultText}
      </p>
    ) : null;
  }
  const disabled = pending !== null;
  return (
    <PanelFooter className="space-y-3 border-t border-border/60 p-4">
      <p className="text-xs text-muted-foreground" role="status">
        {resultText}
      </p>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={disabled}
          className="text-destructive hover:text-destructive"
          onClick={() => {
            detach(prepare("delete", signal), Reason.DomCallback);
          }}
        >
          <Trash size={15} />
          {drafts.state === "hasData" &&
          drafts.data.every((mail) => {
            return !!mail.gmailMessageId;
          })
            ? t(($) => {
                return $.chat.mail.gmailTrash;
              })
            : t(($) => {
                return $.chat.actions.delete;
              })}
        </Button>
        <Button
          type="button"
          size="sm"
          disabled={
            disabled ||
            readyDrafts.state !== "hasData" ||
            readyDrafts.data.length === 0
          }
          className="ml-auto"
          onClick={() => {
            detach(prepare("send", signal), Reason.DomCallback);
          }}
        >
          <Send size={15} />
          {t(($) => {
            return $.chat.actions.send;
          })}
        </Button>
      </div>
    </PanelFooter>
  );
}

function ThreadMailRow({
  thread,
  mail,
  showSelection,
}: {
  readonly thread: MailOwner;
  readonly mail: ThreadMailSummary;
  readonly showSelection: boolean;
}) {
  const { t } = useTranslation();
  const selected = useGet(thread.mail.selected$);
  const pending = useGet(thread.mail.pending$);
  const select = useSet(thread.mail.select$);
  const subject =
    mail.subject ||
    t(($) => {
      return $.chat.mail.manager.noSubject;
    });
  return (
    <div
      className={cn(
        "flex items-center gap-1 border-b border-border/40 last:border-b-0",
        selected.has(mail.mailDraftId) && "bg-state-selected",
      )}
    >
      {showSelection &&
        (mail.status === "draft" && !mail.gmailReview ? (
          <Checkbox
            className="ml-2"
            checked={selected.has(mail.mailDraftId)}
            disabled={pending !== null}
            aria-label={t(
              ($) => {
                return $.chat.mail.manager.selectEmail;
              },
              { subject },
            )}
            onCheckedChange={(checked) => {
              select(mail.mailDraftId, checked);
            }}
          />
        ) : (
          <span aria-hidden="true" className="ml-2 h-4 w-4 shrink-0" />
        ))}
      <ThreadMailLink
        thread={thread}
        destination={{
          view: "detail",
          mailDraftId: mail.mailDraftId,
          fromList: true,
        }}
        disabled={pending !== null}
        className={cn(
          buttonVariants({ variant: "quiet" }),
          "h-auto min-w-0 flex-1 justify-start gap-3 rounded-lg px-2 py-3 text-left",
        )}
        aria-label={t(
          ($) => {
            return $.chat.mail.manager.openEmail;
          },
          { subject },
        )}
      >
        <div className="min-w-0 flex-1 space-y-1">
          <p className="truncate text-sm font-medium">{subject}</p>
          <p className="truncate text-xs font-normal text-muted-foreground">
            {mail.from}
          </p>
        </div>
        <span className="shrink-0 rounded-md bg-muted px-2 py-1 text-xs font-normal text-muted-foreground">
          {mail.gmailReview === "trashing"
            ? t(($) => {
                return $.chat.mail.batch.unknown;
              })
            : mail.status === "sending"
              ? t(($) => {
                  return $.chat.mail.status.sending;
                })
              : mail.status === "queued"
                ? t(($) => {
                    return $.chat.mail.status.queued;
                  })
                : mail.status === "sent"
                  ? t(($) => {
                      return $.chat.mail.manager.sent;
                    })
                  : t(($) => {
                      return $.chat.mail.manager.draft;
                    })}
        </span>
        <ChevronRight size={14} className="text-muted-foreground" />
      </ThreadMailLink>
    </div>
  );
}

function ThreadMailConfirmation({ thread }: { readonly thread: MailOwner }) {
  const { t } = useTranslation();
  const pending = useGet(thread.mail.pending$);
  const reviewing = useGet(thread.mail.approval$) !== null;
  const cancel = useSet(thread.mail.cancel$);
  const [confirmation, confirm] = useLoadableSet(thread.mail.confirm$);
  const sendingRequest = useGet(thread.mail.running$);
  const busy = sendingRequest || confirmation.state === "loading";
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const sending = pending?.action === "send";
  const count = pending?.mails.length ?? 0;
  const trash = pending?.mails.some((mail) => {
    return !!mail.gmailMessageId;
  });
  const onlyTrash = pending?.mails.every((mail) => {
    return !!mail.gmailMessageId;
  });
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
                    return $.chat.mail.manager.sendTitle;
                  },
                  { quantity: count },
                )
              : onlyTrash
                ? t(($) => {
                    return $.chat.mail.gmailTrash;
                  })
                : t(
                    ($) => {
                      return $.chat.mail.manager.deleteTitle;
                    },
                    { quantity: count },
                  )}
          </DialogTitle>
          <DialogDescription>
            {sending
              ? t(
                  ($) => {
                    return $.chat.mail.manager.sendDescription;
                  },
                  { quantity: count },
                )
              : trash
                ? t(($) => {
                    return $.chat.mail.gmailTrashDescription;
                  })
                : t(
                    ($) => {
                      return $.chat.mail.manager.deleteDescription;
                    },
                    { quantity: count },
                  )}
          </DialogDescription>
        </DialogHeader>
        <GmailSendReview review$={thread.mail.approval$} />
        {!reviewing && (
          <DialogFooter>
            <Button variant="outline" disabled={busy} onClick={cancel}>
              {t(($) => {
                return $.chat.mail.manager.cancel;
              })}
            </Button>
            <Button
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
                : onlyTrash
                  ? t(($) => {
                      return $.chat.mail.gmailTrash;
                    })
                  : t(($) => {
                      return $.chat.actions.delete;
                    })}
            </Button>
          </DialogFooter>
        )}
      </DialogContent>
    </Dialog>
  );
}
