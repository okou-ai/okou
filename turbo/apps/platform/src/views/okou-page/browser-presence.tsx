import { Hand, UserRound } from "lucide-react";
import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import type { BrowserPresenceSignals } from "../../signals/chat-page/browser-presence.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

const PILL_CLASS_NAME =
  "pointer-events-auto absolute bottom-4 left-1/2 flex max-w-[calc(100%-2rem)] -translate-x-1/2 items-center gap-2 rounded-full border border-surface-border bg-card py-1 pr-1 pl-3.5 text-[13px] leading-5 text-foreground shadow-surface";

export function BrowserPresence({
  presence,
}: {
  readonly presence: BrowserPresenceSignals;
}) {
  const { t } = useTranslation();

  const memberInControl = useGet(presence.memberInControl$);
  const setControl = useSet(presence.setControl$);
  const rootSignal = useGet(rootSignal$);

  return (
    <div className={PILL_CLASS_NAME}>
      {memberInControl && (
        <>
          <UserRound
            aria-hidden
            className="shrink-0 text-muted-foreground"
            size={14}
          />
          <span role="status" className="truncate">
            {t(($) => {
              return $.browserSession.presence.memberInControl;
            })}
          </span>
        </>
      )}
      <Button
        type="button"
        variant={memberInControl ? "default" : "outline"}
        size="xs"
        className="shrink-0 rounded-full text-[13px]"
        onClick={() => {
          detach(
            setControl(!memberInControl, rootSignal),
            Reason.DomCallback,
            "change cloud browser control",
          );
        }}
      >
        {!memberInControl && <Hand />}
        {memberInControl
          ? t(($) => {
              return $.browserSession.presence.handBack;
            })
          : t(($) => {
              return $.browserSession.presence.takeOver;
            })}
      </Button>
    </div>
  );
}
