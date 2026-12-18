import { Button, cn } from "@okouai/ui";
import { useLoadableState, useSet } from "ccstate-react";
import { Clock, Mail, RotateCcw } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { MailDraftSignals } from "../../signals/chat-page/mail-draft.ts";

export function MailDraftTimeout({
  signals,
  inline = false,
}: {
  readonly signals: MailDraftSignals;
  readonly inline?: boolean;
}) {
  const { t } = useTranslation();
  const reload = useSet(signals.reloadDraft$);
  const pending = useLoadableState(signals.draft$) === "loading";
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
        <Clock className="text-muted-foreground" size={24} />
      )}
      <div role="status" className={cn("min-w-0 text-sm", inline && "flex-1")}>
        <div className="font-medium">
          {t(($) => {
            return $.chat.mail.loadFailed;
          })}
        </div>
        <div className="text-muted-foreground">
          {pending
            ? t(($) => {
                return $.chat.mail.loadingDetails;
              })
            : t(($) => {
                return $.chat.mail.gmailTimeout;
              })}
        </div>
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
