import {
  Button,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  Skeleton,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useLoadableState, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  closeGrokDialog$,
  grokDialog$,
  grokFlow$,
  grokOperation$,
  startGrokSignIn$,
} from "../../../../signals/okou-page/settings/grok-device-auth.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { DeviceCodePanel } from "./device-code-panel.tsx";

export function GrokDeviceAuthDialog() {
  const { t } = useTranslation();
  const dialog = useGet(grokDialog$);
  const flow = useGet(grokFlow$);
  const operationState = useLoadableState(grokOperation$);
  const close = useSet(closeGrokDialog$);
  const retry = useSet(startGrokSignIn$);
  const pageSignal = useGet(pageSignal$);
  if (!dialog.open) {
    return null;
  }
  const title = t(
    ($) => {
      return $.connectors.connectDialog.device.connect;
    },
    { connector: "Grok" },
  );
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          detach(close(pageSignal), Reason.DomCallback);
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
        </DialogHeader>
        {operationState === "hasError" || flow.status === "error" ? (
          <>
            <p role="alert" className="text-sm text-destructive">
              {flow.status === "error"
                ? flow.message
                : t(($) => {
                    return $.connectors.connectDialog.errors.failed;
                  })}
            </p>
            <Button
              onClick={() => {
                detach(retry(pageSignal), Reason.DomCallback);
              }}
            >
              {title}
            </Button>
          </>
        ) : flow.status === "pending" ? (
          <DeviceCodePanel userCode={flow.verificationCode}>
            <a
              className={buttonVariants()}
              href={flow.browserUrl}
              target="_blank"
              rel="noopener noreferrer"
            >
              {t(($) => {
                return $.connectors.connectDialog.device.openPage;
              })}
            </a>
          </DeviceCodePanel>
        ) : (
          <Skeleton className="h-40 w-full" />
        )}
      </DialogContent>
    </Dialog>
  );
}
