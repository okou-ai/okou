import { Hand, MousePointer2 } from "lucide-react";
import { ToggleButton, TooltipHint, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import type { BrowserPresenceSignals } from "../../signals/chat-page/browser-presence.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function BrowserPresence({
  presence,
}: {
  readonly presence: BrowserPresenceSignals;
}) {
  const { t } = useTranslation();

  const memberInControl = useGet(presence.memberInControl$);
  const setControl = useSet(presence.setControl$);
  const rootSignal = useGet(rootSignal$);

  const label = memberInControl
    ? t(($) => {
        return $.browserSession.presence.handBack;
      })
    : t(($) => {
        return $.browserSession.presence.takeOver;
      });
  const status = t(($) => {
    return $.browserSession.presence.memberInControl;
  });

  const button = (
    <ToggleButton
      selected={memberInControl}
      className={cn(
        "h-8 shrink-0 justify-center gap-1.5 px-2 py-0 text-xs @lg/browser-header:px-2.5 @lg/browser-header:text-[13px]",
        memberInControl ? "hover:bg-primary/20" : "text-foreground",
      )}
      onClick={() => {
        detach(
          setControl(!memberInControl, rootSignal),
          Reason.DomCallback,
          "change cloud browser control",
        );
      }}
    >
      {memberInControl ? (
        <MousePointer2
          size={15}
          aria-hidden
          className="hidden @lg/browser-header:block"
        />
      ) : (
        <Hand
          size={15}
          aria-hidden
          className="hidden @lg/browser-header:block"
        />
      )}
      <span>{label}</span>
    </ToggleButton>
  );

  return (
    <>
      {memberInControl ? (
        <>
          <TooltipHint role="tooltip" side="bottom" render={button}>
            {status}
          </TooltipHint>
          <span role="status" className="sr-only">
            {status}
          </span>
        </>
      ) : (
        button
      )}
    </>
  );
}
