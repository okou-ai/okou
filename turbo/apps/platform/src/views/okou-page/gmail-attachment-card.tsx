import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, cn } from "@okouai/ui";
import { Check, Paperclip } from "lucide-react";
import type { GmailAttachmentSignals } from "../../signals/chat-page/gmail-attachment.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "./components/chat-card.tsx";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";

export function GmailAttachmentCard({
  signals,
}: {
  signals: GmailAttachmentSignals;
}) {
  const { t } = useTranslation();
  const status = useGet(signals.status$);
  const pageSignal = useGet(pageSignal$);
  const cancel = useSet(signals.cancel$);
  const [operation, approve] = useLoadableSet(signals.approve$);
  const busy = status === "busy" || operation.state === "loading";
  const submitted = status === "submitted";
  const closed = status === "closed";
  const done = submitted || closed;
  const unavailable =
    operation.state === "hasData" && operation.data === "unavailable";
  const failed = !done && (unavailable || operation.state === "hasError");
  return (
    <ChatCard className="flex w-full min-w-0 flex-col gap-3 p-4 text-left">
      <div className="flex items-center gap-3">
        <span className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/50 bg-background">
          <ConnectorIcon icon={connectorCatalogIcon("gmail")} size={23} />
        </span>
        <div className="min-w-0">
          <div className="text-[0.9375rem] font-medium leading-6 text-foreground">
            {t(($) => {
              return $.chat.gmailAttachment.title;
            })}
          </div>
          <bdi className="block break-all text-sm text-muted-foreground">
            {t(
              ($) => {
                return $.chat.mail.batch.fromSender;
              },
              { sender: signals.sender },
            )}
          </bdi>
        </div>
      </div>
      <ul className="flex flex-col gap-2 rounded-lg bg-muted/50 px-3 py-2.5">
        {signals.filenames.map((filename) => {
          return (
            <li
              key={filename}
              className="flex items-start gap-2 text-sm leading-5"
            >
              <Paperclip
                className="mt-0.5 shrink-0 text-muted-foreground"
                size={16}
                aria-hidden="true"
              />
              <bdi className="break-all">{filename}</bdi>
            </li>
          );
        })}
      </ul>
      <div className="grid text-sm leading-5">
        <p
          className={cn(
            "col-start-1 row-start-1 text-muted-foreground",
            failed && "invisible",
          )}
        >
          {t(($) => {
            return $.chat.gmailAttachment.review;
          })}
        </p>
        {failed && (
          <p className="col-start-1 row-start-1 text-destructive" role="alert">
            {t(($) => {
              return unavailable
                ? $.chat.gmailAttachment.unavailable
                : $.chat.gmailAttachment.failed;
            })}
          </p>
        )}
      </div>
      <div className="grid items-center">
        <div
          inert={done}
          className={cn(
            "col-start-1 row-start-1 flex flex-wrap justify-end gap-2",
            done && "invisible",
          )}
        >
          <Button
            type="button"
            variant="neutral"
            disabled={busy || done}
            onClick={() => {
              cancel();
            }}
          >
            {t(($) => {
              return $.chat.actions.cancel;
            })}
          </Button>
          <Button
            type="button"
            pending={busy}
            disabled={done}
            className="h-auto min-h-9 max-w-full whitespace-normal py-2"
            onClick={() => {
              detach(approve(pageSignal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.chat.gmailAttachment.approve;
            })}
          </Button>
        </div>
        <p
          role="status"
          className="pointer-events-none col-start-1 row-start-1 flex items-center gap-2 text-sm text-muted-foreground"
        >
          {submitted && <Check size={16} aria-hidden="true" />}
          {done &&
            t(($) => {
              return submitted
                ? $.chat.gmailAttachment.submitted
                : $.chat.gmailAttachment.closed;
            })}
        </p>
      </div>
    </ChatCard>
  );
}
