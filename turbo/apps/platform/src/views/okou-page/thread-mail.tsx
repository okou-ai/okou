import type { ThreadMailSummary } from "@okouai/api-contracts/contracts/mail";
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
  Input,
  Popover,
  PopoverContent,
  Skeleton,
  Toggle,
  ToggleGroup,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ComponentProps } from "react";
import { ChevronRight, Loader2, Mail, Search, Send, Trash } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import type {
  MailResult,
  ThreadMailFilter,
} from "../../signals/chat-page/thread-mail.ts";
import {
  navigateThreadMail$,
  openThreadMailList$,
} from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import {
  threadMailRoute,
  type ThreadMailDestination,
} from "../../signals/chat-page/thread-mail-location.ts";
import { hash$, pathname$, searchParams$ } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { ChatPanelEmptyState } from "./chat-panel-empty-state.tsx";
import {
  CHAT_HEADER_PANEL_CLASS,
  ChatHeaderPanelHeader,
} from "./chat-header-panel.tsx";
import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { emptyMailImg } from "./platform-assets.ts";

export function ThreadMailLink({
  thread,
  destination,
  disabled = false,
  onClick,
  className,
  ...props
}: Omit<ComponentProps<"a">, "href"> & {
  readonly thread: ChatPanelSignals;
  readonly destination: ThreadMailDestination;
  readonly disabled?: boolean;
}) {
  const pathname = useGet(pathname$);
  const searchParams = useGet(searchParams$);
  const currentHash = useGet(hash$);
  const signal = useGet(pageSignal$);
  const navigate = useSet(navigateThreadMail$);
  const { params, hash } = threadMailRoute(
    searchParams,
    currentHash,
    thread.threadId,
    destination,
  );
  return (
    <a
      {...props}
      href={`${pathname}?${params.toString()}${hash}`}
      aria-disabled={disabled || undefined}
      tabIndex={disabled ? -1 : props.tabIndex}
      className={cn(className, disabled && "pointer-events-none opacity-50")}
      onClick={(event) => {
        onClick?.(event);
        if (disabled) {
          event.preventDefault();
          return;
        }
        if (shouldHandleLinkClick(event)) {
          // Only plain activation updates this page; modified links retain
          // their native destination and browsing context.
          event.preventDefault();
          detach(navigate(thread, destination, signal), Reason.DomCallback);
        }
      }}
    />
  );
}

export function ThreadMailButton({
  thread,
  largeTarget = false,
  menuAnchor,
}: {
  readonly thread: ChatPanelSignals;
  readonly largeTarget?: boolean;
  readonly menuAnchor?: HTMLElement | null;
}) {
  const exists = useGet(thread.threadExists$);
  return exists ? (
    <ThreadMailButtonInner
      thread={thread}
      largeTarget={largeTarget}
      menuAnchor={menuAnchor}
    />
  ) : null;
}

function ThreadMailButtonInner({
  thread,
  largeTarget,
  menuAnchor,
}: {
  readonly thread: ChatPanelSignals;
  readonly largeTarget: boolean;
  readonly menuAnchor?: HTMLElement | null;
}) {
  const { t } = useTranslation();
  const open = useGet(thread.mail.open$);
  const openList = useSet(openThreadMailList$);
  const close = useSet(thread.mail.close$);
  const target = useGet(thread.sidebar.target$);
  const pending = useGet(thread.mail.pending$);
  return (
    <>
      <Popover
        open={open}
        onOpenChange={(next, details) => {
          if (!next && pending !== null) {
            details.cancel();
            return;
          }
          if (next) {
            openList(thread);
          } else {
            close();
          }
        }}
      >
        {menuAnchor === undefined && (
          <ChatHeaderIconButton
            thread={thread}
            icon={<Mail size={18} />}
            label={t(($) => {
              return $.chat.mail.manager.open;
            })}
            largeTarget={largeTarget}
            usage={{ kind: "popup", popup: "popover" }}
          />
        )}
        <PopoverContent
          anchor={menuAnchor}
          align="end"
          sideOffset={8}
          aria-label={t(($) => {
            return $.chat.mail.manager.title;
          })}
          finalFocus={
            target?.type === "email-draft" && target.fromMailList
              ? false
              : menuAnchor === undefined
                ? undefined
                : () => {
                    return menuAnchor;
                  }
          }
          className={CHAT_HEADER_PANEL_CLASS}
        >
          <ThreadMailList thread={thread} />
        </PopoverContent>
      </Popover>
      <ThreadMailConfirmation thread={thread} />
    </>
  );
}

function ThreadMailList({ thread }: { readonly thread: ChatPanelSignals }) {
  return (
    <>
      <ThreadMailHeader thread={thread} />
      <ThreadMailSelection thread={thread} />
      <ThreadMailRows thread={thread} />
      <ThreadMailFooter thread={thread} />
    </>
  );
}

function ThreadMailHeader({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const manager = thread.mail;
  const mails = useLastLoadable(manager.mails$);
  const query = useGet(manager.query$);
  const setQuery = useSet(manager.setQuery$);
  // The first list stands in as a skeleton; later reloads keep the last list.
  const loading = mails.state === "loading";
  // Search and filters have nothing to act on until the chat has an email.
  const empty = mails.state === "hasData" && mails.data.length === 0;
  return (
    <ChatHeaderPanelHeader
      icon={<Mail size={18} />}
      title={t(($) => {
        return $.chat.mail.manager.title;
      })}
      count={mails.state === "hasData" ? mails.data.length : undefined}
      closeLabel={t(($) => {
        return $.chat.mail.manager.close;
      })}
    >
      {loading && <ThreadMailHeaderSkeleton />}
      {!loading && !empty && (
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
    </ChatHeaderPanelHeader>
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

function ThreadMailFilters({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const mails = useLastLoadable(thread.mail.mails$);
  const filter = useGet(thread.mail.filter$);
  const setFilter = useSet(thread.mail.setFilter$);
  const allMails = mails.state === "hasData" ? mails.data : [];
  const filters: readonly {
    readonly value: ThreadMailFilter;
    readonly label: string;
  }[] = [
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
      onValueChange={(value) => {
        const next = value[0];
        if (next !== undefined) {
          setFilter(next);
        }
      }}
      className="gap-1"
    >
      {filters.map((item) => {
        const count = allMails.filter((mail) => {
          return item.value === "all" || mail.status === item.value;
        }).length;
        return (
          <Toggle
            key={item.value}
            value={item.value}
            variant="quiet"
            size="sm"
            aria-label={item.label}
          >
            {item.label}
            <span className="text-xs text-muted-foreground">{count}</span>
          </Toggle>
        );
      })}
    </ToggleGroup>
  );
}

function ThreadMailSelection({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const filtered = useLastLoadable(thread.mail.filteredDrafts$);
  const selected = useGet(thread.mail.selected$);
  const pending = useGet(thread.mail.pending$);
  const selectAll = useSet(thread.mail.selectAll$);
  const signal = useGet(pageSignal$);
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

function ThreadMailRows({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const mails = useLastLoadable(thread.mail.mails$);
  const filtered = useLastLoadable(thread.mail.filtered$);
  const listRef = useSet(thread.mail.listRef$);
  const rows = filtered.state === "hasData" ? filtered.data : [];
  const showSelection = rows.some((mail) => {
    return mail.status === "draft";
  });
  return (
    <div
      ref={filtered.state === "hasData" ? listRef : undefined}
      className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-2 py-3"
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
          className="px-4 py-6"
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
    </div>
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

function formatThreadMailResult(
  result: MailResult,
  t: ReturnType<typeof useTranslation>["t"],
): string {
  if (
    result.queued > 0 &&
    result.notStarted === 0 &&
    result.awaitingConfirmation === 0
  ) {
    if (result.failed > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultQueuedFailed;
        },
        {
          succeeded: result.succeeded,
          queued: result.queued,
          failed: result.failed,
        },
      );
    }
    if (result.succeeded > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultQueued;
        },
        { succeeded: result.succeeded, queued: result.queued },
      );
    }
    return t(
      ($) => {
        return $.chat.mail.manager.resultQueuedOnly;
      },
      { queued: result.queued },
    );
  }
  if (result.notStarted > 0) {
    if (result.awaitingConfirmation > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultStoppedAwaiting;
        },
        {
          succeeded: result.succeeded,
          failed: result.failed,
          awaitingConfirmation: result.awaitingConfirmation,
          remaining: result.notStarted,
        },
      );
    }
    if (result.failed > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultStoppedFailed;
        },
        {
          succeeded: result.succeeded,
          failed: result.failed,
          remaining: result.notStarted,
        },
      );
    }
    return t(
      ($) => {
        return $.chat.mail.manager.resultStopped;
      },
      { succeeded: result.succeeded, remaining: result.notStarted },
    );
  }
  if (result.awaitingConfirmation > 0) {
    return t(
      ($) => {
        return $.chat.mail.manager.resultAwaiting;
      },
      {
        succeeded: result.succeeded,
        failed: result.failed,
        awaitingConfirmation: result.awaitingConfirmation,
      },
    );
  }
  return t(
    ($) => {
      return $.chat.mail.manager.result;
    },
    { succeeded: result.succeeded, failed: result.failed },
  );
}

function ThreadMailFooter({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const drafts = useLastLoadable(thread.mail.selectedMails$);
  const readyDrafts = useLastLoadable(thread.mail.selectedDrafts$);
  const filtered = useLastLoadable(thread.mail.filtered$);
  const pending = useGet(thread.mail.pending$);
  const result = useGet(thread.mail.result$);
  const prepare = useSet(thread.mail.prepare$);
  const signal = useGet(pageSignal$);
  const draftCount = drafts.state === "hasData" ? drafts.data.length : 0;
  const resultText = result
    ? formatThreadMailResult(result, t)
    : t(($) => {
        return $.chat.mail.manager.draftOnly;
      });

  if (
    draftCount === 0 ||
    filtered.state !== "hasData" ||
    !filtered.data.some((mail) => {
      return mail.status === "draft";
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
    <div className="shrink-0 space-y-3 border-t border-border/60 p-4">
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
          {t(($) => {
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
    </div>
  );
}

function ThreadMailRow({
  thread,
  mail,
  showSelection,
}: {
  readonly thread: ChatPanelSignals;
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
        (mail.status === "draft" ? (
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
          {mail.status === "sending"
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

function ThreadMailConfirmation({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const pending = useGet(thread.mail.pending$);
  const cancel = useSet(thread.mail.cancel$);
  const [confirmation, confirm] = useLoadableSet(thread.mail.confirm$);
  const busy = confirmation.state === "loading";
  const signal = useGet(pageSignal$);
  const sending = pending?.action === "send";
  const count = pending?.mails.length ?? 0;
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
              : t(
                  ($) => {
                    return $.chat.mail.manager.deleteDescription;
                  },
                  { quantity: count },
                )}
          </DialogDescription>
        </DialogHeader>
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
                  return $.chat.actions.delete;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
