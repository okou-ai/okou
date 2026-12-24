import { useLoadableSet } from "ccstate-react/experimental";
import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, cn } from "@okouai/ui";
import type { MailDraftSignals } from "../../signals/chat-page/mail-draft.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

export function GmailBounceAccessCard({
  signals,
  attached = false,
}: {
  readonly attached?: boolean;
  readonly signals: MailDraftSignals;
}) {
  const { t } = useTranslation();
  const { offer$, connect$, mount$ } = signals.bounceAccess;
  const mount = useSet(mount$);
  const offer = useLoadable(offer$);
  const [loading, connect] = useLoadableSet(connect$);
  const busy = loading.state === "loading";
  const view = useViewSignal();
  if (offer.state !== "hasData" || !offer.data) {
    return <div ref={mount} hidden />;
  }
  const account = t(
    ($) => {
      return $.chat.mail.bounceAccess.account;
    },
    { email: offer.data.email },
  );
  return (
    <div
      ref={mount}
      data-bounce-offer
      className={cn(
        "flex w-full min-w-0 max-w-xl items-center border-border/70 bg-card px-4 text-left text-xs",
        attached
          ? "h-10 shrink-0 gap-x-2 rounded-b-[var(--okou-chat-card-radius)] border-x border-b"
          : "mt-2 flex-wrap gap-x-3 gap-y-1.5 rounded-xl border py-2",
      )}
      aria-busy={busy}
    >
      <div
        className={cn(
          "min-w-0 wrap-anywhere",
          attached
            ? "max-h-full flex-1 overflow-y-auto text-[11px] leading-[13px]"
            : "flex-[1_1_15rem] space-y-0.5",
        )}
      >
        {!attached && (
          <p>
            {t(($) => {
              return $.chat.mail.bounceAccess.description;
            })}
          </p>
        )}
        <p className="text-muted-foreground">{account}</p>
      </div>
      <Button
        type="button"
        aria-description={account}
        size="xs"
        variant="neutral"
        className={cn(
          "ml-auto shrink-0",
          attached
            ? "h-auto min-h-7 max-w-[42%] px-2 text-[11px] leading-3 whitespace-normal wrap-anywhere"
            : "text-xs",
        )}
        pending={busy}
        onClick={() => {
          detach(connect(view), Reason.DomCallback);
        }}
      >
        {t(($) => {
          return $.chat.mail.bounceAccess.enable;
        })}
      </Button>
    </div>
  );
}
