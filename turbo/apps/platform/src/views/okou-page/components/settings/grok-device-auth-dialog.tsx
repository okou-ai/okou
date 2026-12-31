import { Skeleton } from "@okouai/ui/components/ui/skeleton";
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
import { brandName$ } from "../../../../signals/branding.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  DeviceAuthDialogShell,
  DeviceAuthStartContent,
} from "./device-auth-dialog-shell.tsx";
import { DeviceCodePanel } from "./device-code-panel.tsx";

export function GrokDeviceAuthDialog() {
  const { t } = useTranslation();
  const dialog = useGet(grokDialog$);
  const close = useSet(closeGrokDialog$);
  const reconnect = dialog.mode === "reconnect";
  const title = reconnect
    ? t(($) => {
        return $.settings.models.deviceAuth.grok.reconnectTitle;
      })
    : t(($) => {
        return $.settings.models.deviceAuth.grok.connectTitle;
      });
  return (
    <DeviceAuthDialogShell
      open={dialog.open}
      close={close}
      iconType="grok"
      title={title}
      variant="device-code"
    >
      <GrokDeviceAuthBody reconnect={reconnect} />
    </DeviceAuthDialogShell>
  );
}

function GrokDeviceAuthBody({ reconnect }: { readonly reconnect: boolean }) {
  const brandName = useGet(brandName$);
  const { t } = useTranslation();
  const flow = useGet(grokFlow$);
  const operationState = useLoadableState(grokOperation$);
  const retry = useSet(startGrokSignIn$);
  const pageSignal = useGet(pageSignal$);
  if (operationState === "hasError" || flow.status === "error") {
    return (
      <DeviceAuthStartContent
        testId="grok-device-auth-start"
        message={
          flow.status === "error"
            ? flow.message
            : t(($) => {
                return $.connectors.connectDialog.errors.failed;
              })
        }
        label={
          reconnect
            ? t(($) => {
                return $.settings.models.deviceAuth.grok.reconnectAction;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.grok.signIn;
              })
        }
        onStart={() => {
          detach(retry(pageSignal), Reason.DomCallback);
        }}
      />
    );
  }
  if (flow.status !== "pending") {
    return <Skeleton className="h-40 w-full" />;
  }
  return (
    <DeviceCodePanel
      userCode={flow.verificationCode}
      instructions={t(
        ($) => {
          return $.settings.models.deviceAuth.deviceCode.instructions;
        },
        { brandName, provider: "xAI" },
      )}
      codeLabel={t(($) => {
        return $.settings.models.deviceAuth.deviceCode.label;
      })}
    >
      <a
        className={buttonVariants()}
        href={flow.browserUrl}
        target="_blank"
        rel="noopener noreferrer"
      >
        {t(($) => {
          return $.settings.models.deviceAuth.deviceCode.openApproval;
        })}
      </a>
    </DeviceCodePanel>
  );
}
