import { Button } from "@okouai/ui";
import { useLoadableState, useSet } from "ccstate-react";
import { Clock, Mail, RotateCcw } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  isGmailDraftTimeout,
  type MailDraftSignals,
} from "../../signals/chat-page/mail-draft.ts";
import { ChatActionCardBody } from "./components/chat-action-card.tsx";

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
  const message = (
    <span role="status">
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
    </span>
  );
  const retry = (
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
  );
  if (inline) {
    return (
      <ChatActionCardBody icon={<Icon size={22} />} title={message}>
        {retry}
      </ChatActionCardBody>
    );
  }
  return (
    <div className="flex flex-col items-center gap-3 text-center">
      <Icon className="text-muted-foreground" size={24} />
      <div className="min-w-0 text-sm font-medium">{message}</div>
      {retry}
    </div>
  );
}
