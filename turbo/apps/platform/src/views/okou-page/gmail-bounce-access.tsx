import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button } from "@okouai/ui";
import { Loader2 } from "lucide-react";
import type { MailDraftSignals } from "../../signals/chat-page/mail-draft.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function GmailBounceAccessCard({
  signals,
}: {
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
      className="mt-2 w-full min-w-0 max-w-xl space-y-2 rounded-xl border border-border/70 bg-card px-4 py-3 text-left text-sm"
      aria-busy={busy}
    >
      <p>
        {t(($) => {
          return $.chat.mail.bounceAccess.description;
        })}
      </p>
      <p className="break-words text-xs text-muted-foreground">
        {t(
          ($) => {
            return $.chat.mail.bounceAccess.account;
          },
          {
            email: offer.data.email,
          },
        )}
      </p>
      <div className="flex flex-wrap justify-end gap-2">
        <Button
          type="button"
          size="sm"
          variant="ghost"
          disabled={busy}
          onClick={() => {
            return dismiss();
          }}
        >
          {t(($) => {
            return $.chat.mail.bounceAccess.later;
          })}
        </Button>
        <Button
          type="button"
          size="sm"
          disabled={busy}
          onClick={() => {
            detach(connect(page), Reason.DomCallback);
          }}
        >
          {busy ? (
            <Loader2
              aria-hidden="true"
              className="size-4 motion-safe:animate-spin"
            />
          ) : null}
          {t(($) => {
            return $.chat.mail.bounceAccess.enable;
          })}
        </Button>
      </div>
    </div>
  );
}
