import { Button, cn } from "@okouai/ui";
import { useLoadableState, useSet } from "ccstate-react";
import { Clock, Mail, RotateCcw } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  isGmailDraftTimeout,
  type MailDraftSignals,
} from "../../signals/chat-page/mail-draft.ts";

export function MailDraftRetry({
  signals,
  error,
  inline = false,
}: {
  readonly signals: MailDraftSignals;
  readonly error: unknown;
  readonly inline?: boolean;
}) {
  const { t } = useTranslation();
  const reload = useSet(signals.reloadDraft$);
  const pending = useLoadableState(signals.draft$) === "loading";
  const timeout = isGmailDraftTimeout(error);
  const Icon = timeout ? Clock : Mail;
  return (
    <div
      className={cn(
        "flex items-center gap-3",
        inline
          ? "h-full rounded-[var(--okou-chat-card-radius)] border border-border/70 bg-card px-3 text-left @container"
          : "flex-col text-center",
      )}
    >
      {inline ? (
        <span className="hidden size-10 shrink-0 items-center justify-center rounded-lg bg-gray-50 @[25rem]:flex">
          <Mail size={20} />
        </span>
      ) : (
        <Icon className="text-muted-foreground" size={24} />
      )}
      <div
        role="status"
        className={cn(
          "min-w-0 text-sm font-medium",
          inline && "flex-1 leading-tight",
        )}
      >
        {pending
          ? t(($) => {
              return $.chat.mail.loadingDetails;
            })
          : timeout
            ? t(($) => {
                return $.chat.mail.gmailTimeout;
              })
            : t(($) => {
                return $.chat.mail.loadFailed;
              })}
      </div>
      <Button
        size={inline ? "sm" : "default"}
        pending={pending}
        onClick={() => {
          reload();
        }}
      >
        <RotateCcw className={inline ? "hidden @[25rem]:block" : undefined} />
        {t(($) => {
          return $.chat.errors.recovery.tryAgain;
        })}
      </Button>
    </div>
  );
}
