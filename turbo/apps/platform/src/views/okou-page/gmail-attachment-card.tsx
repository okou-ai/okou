import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { Check, LoaderCircle, Paperclip, X } from "lucide-react";
import type { GmailAttachmentSignals } from "../../signals/chat-page/gmail-attachment.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatNoticeCard } from "./components/chat-notice-card.tsx";

export function GmailAttachmentCard({
  signals,
}: {
  signals: GmailAttachmentSignals;
}) {
  const { t } = useTranslation();
  const status = useGet(signals.status$);
  const files = useGet(signals.files$);
  const select = useSet(signals.select$);
  const busy = status === "busy";
  const submitted = status === "submitted";
  const closed = status === "closed";
  const pick = t(($) => {
    return $.chat.gmailAttachment.pick;
  });
  const title = t(($) => {
    return $.chat.gmailAttachment.title;
  });
  const hint = t(($) => {
    return $.chat.gmailAttachment.hint;
  });
  return (
    <ChatNoticeCard
      className="flex min-w-0 flex-col justify-between gap-3 p-3 text-left @[640px]:flex-row @[640px]:items-center"
      onDragOver={(event) => {
        event.preventDefault();
        event.stopPropagation();
      }}
      onDrop={(event) => {
        event.preventDefault();
        event.stopPropagation();
        if (event.dataTransfer.files.length) {
          select([...event.dataTransfer.files]);
        }
      }}
    >
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
          {submitted ? (
            <Check size={20} aria-hidden="true" />
          ) : (
            <Paperclip size={20} aria-hidden="true" />
          )}
        </div>
        <div className="min-w-0">
          <div className="truncate text-[0.9375rem] font-medium leading-6 text-foreground">
            {title}
          </div>
          <div
            role="status"
            className="line-clamp-2 text-sm leading-5 text-muted-foreground"
          >
            {submitted
              ? t(($) => {
                  return $.chat.gmailAttachment.submitted;
                })
              : closed
                ? t(($) => {
                    return $.chat.gmailAttachment.closed;
                  })
                : status === "invalid"
                  ? t(($) => {
                      return $.chat.gmailAttachment.invalid;
                    })
                  : hint}
          </div>
        </div>
      </div>
      {!submitted && !closed && (
        <label className="relative flex h-9 shrink-0 cursor-pointer items-center justify-center rounded-lg bg-primary px-3 text-sm font-medium text-primary-foreground hover:bg-primary/90 focus-within:ring-2 focus-within:ring-ring">
          {pick}
          <input
            className="sr-only"
            type="file"
            multiple
            aria-label={pick}
            disabled={busy}
            onChange={(event) => {
              if (event.currentTarget.files?.length) {
                select([...event.currentTarget.files]);
              }
              event.currentTarget.value = "";
            }}
          />
        </label>
      )}
      {files.length > 0 && !closed && !submitted && (
        <GmailAttachmentReview signals={signals} />
      )}
    </ChatNoticeCard>
  );
}

function GmailAttachmentReview({
  signals,
}: {
  signals: GmailAttachmentSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const files = useGet(signals.files$);
  const select = useSet(signals.select$);
  const remove = useSet(signals.remove$);
  const [operation, approve] = useLoadableSet(signals.approve$);
  const busy =
    useGet(signals.status$) === "busy" || operation.state === "loading";
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !busy) {
          select([]);
        }
      }}
    >
      <DialogContent maxWidth="md" showCloseButton={false} initialFocus={false}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.chat.gmailAttachment.title;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.chat.gmailAttachment.review;
            })}
          </DialogDescription>
        </DialogHeader>
        <ul className="-m-1 flex max-h-[40dvh] flex-col gap-1 overflow-y-auto p-1">
          {files.map(({ file, id }) => {
            return (
              <li
                key={id}
                className="flex min-w-0 items-center justify-between gap-2 rounded-lg bg-muted/50 pl-3 text-sm"
              >
                <bdi className="break-all">{file.name}</bdi>
                <Button
                  type="button"
                  variant="ghost"
                  className="h-9 w-9 shrink-0 p-0"
                  aria-label={t(
                    ($) => {
                      return $.chat.attachments.remove;
                    },
                    {
                      filename: file.name,
                    },
                  )}
                  disabled={busy}
                  onClick={() => {
                    remove(id);
                  }}
                >
                  <X size={16} aria-hidden="true" />
                </Button>
              </li>
            );
          })}
        </ul>
        {operation.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {t(($) => {
              return $.chat.gmailAttachment.failed;
            })}
          </p>
        )}
        <DialogFooter>
          <Button
            type="button"
            variant="ghost"
            disabled={busy}
            onClick={() => {
              return select([]);
            }}
          >
            {t(($) => {
              return $.chat.actions.cancel;
            })}
          </Button>
          <Button
            type="button"
            disabled={busy}
            onClick={() => {
              detach(approve(pageSignal), Reason.DomCallback);
            }}
          >
            {busy && (
              <LoaderCircle
                size={16}
                className="animate-spin"
                aria-hidden="true"
              />
            )}
            {t(($) => {
              return $.chat.gmailAttachment.approve;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
