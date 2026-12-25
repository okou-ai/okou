import { Button } from "@okouai/ui/components/ui/button";
import { useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Globe } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { BrowserAuthorizationSignals } from "../../signals/chat-page/browser-authorization-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "./components/chat-card.tsx";
import {
  PermissionIcon,
  PermissionResult,
} from "./components/permission-card.tsx";

export function BrowserAuthorizationCard({
  signals,
}: {
  signals: BrowserAuthorizationSignals;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const request = useLoadable(signals.request$);
  const [operation, allow] = useLoadableSet(signals.allow$);
  const loading = request.state === "loading";
  const data = request.state === "hasData" ? request.data : null;
  const busy = operation.state === "loading";
  const failed = operation.state === "hasError";
  const enabled =
    data !== null && (data.cloudBrowserEnabled || data.completedAt !== null);
  const unavailable = !loading && !data;

  return (
    <ChatCard
      data-testid="browser-authorization-card"
      className="flex h-[224px] w-full flex-col justify-between gap-3 px-4 py-3 text-left @[320px]:h-[200px] @[640px]:h-[112px] @[640px]:flex-row @[640px]:items-center"
    >
      <div className="flex min-w-0 flex-1 items-center gap-3">
        <PermissionIcon>
          <Globe size={22} aria-hidden />
        </PermissionIcon>
        <div className="min-w-0 flex-1">
          <div className="text-[0.9375rem] font-medium text-foreground">
            {t(($) => {
              return $.authorization.browser.title;
            })}
          </div>
          <p
            className="mt-0.5 text-sm leading-5 text-muted-foreground"
            aria-live="polite"
          >
            {failed
              ? t(($) => {
                  return enabled
                    ? $.authorization.callbackFailed
                    : $.authorization.browser.actionFailed;
                })
              : unavailable
                ? t(($) => {
                    return $.authorization.browser.unavailableDescription;
                  })
                : enabled
                  ? t(($) => {
                      return $.authorization.browser.enabled;
                    })
                  : t(($) => {
                      return $.authorization.browser.cardDescription;
                    })}
          </p>
        </div>
      </div>
      {enabled && !failed ? (
        <PermissionResult allowed className="self-end @[640px]:self-auto">
          {t(($) => {
            return $.authorization.browser.allowed;
          })}
        </PermissionResult>
      ) : (
        !unavailable && (
          <Button
            variant="neutral"
            className="shrink-0 self-end px-3 @[640px]:self-auto"
            disabled={loading || busy}
            pending={loading || busy}
            onClick={() => {
              detach(allow(viewSignal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.authorization.browser.allow;
            })}
          </Button>
        )
      )}
    </ChatCard>
  );
}
