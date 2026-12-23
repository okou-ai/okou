import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, IconButton, cn } from "@okouai/ui";
import { X } from "lucide-react";
import type { MailDraftSignals } from "../../signals/chat-page/mail-draft.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function GmailBounceAccessCard({
  signals,
  attached = false,
}: {
  readonly attached?: boolean;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const { offer$, dismiss$, connect$ } = signals.bounceAccess;
  const offer = useLoadable(offer$);
  const [loading, connect] = useLoadableSet(connect$);
  const busy = loading.state === "loading";
  const page = useGet(pageSignal$);
  const dismiss = useSet(dismiss$);
  if (offer.state !== "hasData" || !offer.data) {
    return null;
  }
  return (
    <div
      className={cn(
        "flex w-full min-w-0 max-w-xl flex-wrap items-center gap-x-3 gap-y-1.5 border-border/70 bg-card px-4 py-2 text-left text-xs",
        attached
          ? "rounded-b-[var(--okou-chat-card-radius)] border-x border-b"
          : "mt-2 rounded-xl border",
      )}
      aria-busy={busy}
    >
      <div className="min-w-0 flex-[1_1_15rem] space-y-0.5 wrap-anywhere">
        <p>
          {t(($) => {
            return $.chat.mail.bounceAccess.description;
          })}
        </p>
        <p className="text-muted-foreground">
          {t(
            ($) => {
              return $.chat.mail.bounceAccess.account;
            },
            { email: offer.data.email },
          )}
        </p>
      </div>
      <div className="ml-auto flex items-center gap-1">
        <Button
          type="button"
          size="xs"
          variant="neutral"
          className="text-xs"
          pending={busy}
          onClick={() => {
            detach(connect(page), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.chat.mail.bounceAccess.enable;
          })}
        </Button>
        <IconButton
          type="button"
          className="size-7 shrink-0 text-muted-foreground hover:text-foreground"
          aria-label={t(($) => {
            return $.chat.mail.bounceAccess.later;
          })}
          showTooltip
          disabled={busy}
          onClick={() => {
            return dismiss();
          }}
        >
          <X size={16} aria-hidden />
        </IconButton>
      </div>
    </div>
  );
}
