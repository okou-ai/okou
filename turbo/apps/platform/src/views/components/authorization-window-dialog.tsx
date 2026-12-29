import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ExternalLink } from "lucide-react";
import { Button } from "@okouai/ui/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import {
  authorizationWindowRequest$,
  cancelAuthorizationWindowRequest$,
  openRequestedAuthorizationWindow$,
} from "../../signals/okou-page/settings/authorization-window.ts";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "../okou-page/components/settings/custom-connector-icon.tsx";
import { ScopeReview } from "../okou-page/components/settings/scope-review-modal.tsx";
import { useConnectorAccountLabel } from "../okou-page/components/settings/use-connector-account-label.ts";

/**
 * Continues a connector authorization after an identity prompt. Its primary
 * button opens the provider's window, so the browser treats that window as
 * user-opened, and the dialog closes as the window opens.
 */
export function AuthorizationWindowDialog() {
  const { t } = useTranslation();
  const request = useGet(authorizationWindowRequest$);
  const openWindow = useSet(openRequestedAuthorizationWindow$);
  const dismiss = useSet(cancelAuthorizationWindowRequest$);
  const accountLabelOf = useConnectorAccountLabel();
  if (!request) {
    return null;
  }
  const { connector, account } = request;
  const label = connector.label;
  const footer = (
    <DialogFooter className="pt-2">
      <Button
        type="button"
        variant="outline"
        onClick={() => {
          dismiss();
        }}
      >
        {t(($) => {
          return $.connectors.actions.cancel;
        })}
      </Button>
      <Button
        type="button"
        onClick={() => {
          openWindow();
        }}
      >
        {request.review
          ? t(($) => {
              return $.connectors.actions.reconnect;
            })
          : t(
              ($) => {
                return $.connectors.authorizationWindow.open;
              },
              { connector: label },
            )}
        <ExternalLink />
      </Button>
    </DialogFooter>
  );
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          dismiss();
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.connectors.actions.close;
        })}
      >
        <DialogHeader className="flex-row items-center gap-3 pr-8 text-left">
          <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
            {connector.kind === "builtin" ? (
              <ConnectorIcon icon={connector.icon} size={22} />
            ) : (
              <CustomConnectorIcon
                id={connector.id}
                displayName={label}
                iconDataUrl={connector.iconDataUrl}
                size={22}
              />
            )}
          </div>
          <div className="flex min-w-0 flex-col gap-1">
            <DialogTitle>
              {request.reconnect
                ? t(
                    ($) => {
                      return $.connectors.authorizationWindow.titleReconnect;
                    },
                    { connector: label },
                  )
                : t(
                    ($) => {
                      return $.connectors.authorizationWindow.titleConnect;
                    },
                    { connector: label },
                  )}
            </DialogTitle>
            {account ? (
              <span className="truncate text-sm text-muted-foreground mac-window:select-text">
                {accountLabelOf(account)}
              </span>
            ) : null}
          </div>
        </DialogHeader>
        {request.review?.connectNotice && (
          <DialogDescription className="mac-window:select-text">
            {t(($) => {
              return $.connectors.accounts.googleWarning;
            })}
          </DialogDescription>
        )}
        {request.review?.scopeDiff$ ? (
          <ScopeReview diff$={request.review.scopeDiff$}>{footer}</ScopeReview>
        ) : (
          <>
            {!request.review && (
              <DialogDescription className="leading-6 mac-window:select-text">
                {t(
                  ($) => {
                    return $.connectors.authorizationWindow.description;
                  },
                  { connector: label },
                )}
              </DialogDescription>
            )}
            {footer}
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}
