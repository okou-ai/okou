import { Button } from "@okouai/ui/components/ui/button";
import { useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Globe } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { BrowserAuthorizationSignals } from "../../signals/chat-page/browser-authorization-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ChatActionCard,
  ChatActionCardBody,
} from "./components/chat-action-card.tsx";
import { PermissionResult } from "./components/permission-card.tsx";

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

  const description = t(($) => {
    return $.authorization.browser.cardDescription;
  });
  return (
    <ChatActionCard data-testid="browser-authorization-card">
      <ChatActionCardBody
        icon={<Globe size={22} aria-hidden />}
        title={t(($) => {
          return $.authorization.browser.cardTitle;
        })}
        description={
          unavailable
            ? t(($) => {
                return $.authorization.browser.unavailableDescription;
              })
            : enabled
              ? t(($) => {
                  return $.authorization.browser.enabled;
                })
              : description
        }
        details={!unavailable && !enabled && <p>{description}</p>}
        error={
          failed &&
          t(($) => {
            return enabled
              ? $.authorization.callbackFailed
              : $.authorization.browser.actionFailed;
          })
        }
      >
        {enabled && !failed ? (
          <PermissionResult allowed>
            {t(($) => {
              return $.chat.permissions.allowed;
            })}
          </PermissionResult>
        ) : (
          !unavailable && (
            <Button
              className="shrink-0 px-3"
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
      </ChatActionCardBody>
    </ChatActionCard>
  );
}
