import { buttonVariants } from "@okouai/ui/components/ui/button";
import { CopyButton } from "@okouai/ui/components/ui/copy-button";
import { useGet, useLoadable, useSet, type Loadable } from "ccstate-react";
import { useTranslation } from "react-i18next";

import { codexSignInWarning } from "../../../../lib/device-auth-terminal.ts";
import { brandName$ } from "../../../../signals/branding.ts";
import {
  closeCodexDeviceAuthDialogPersonal$,
  codexDeviceAuthDialogStatePersonal$,
  codexDeviceAuthFlowStatePersonal$,
  codexDeviceAuthRunOperationPersonal$,
  runCodexDeviceAuthPersonal$,
  type CodexDeviceAuthFlowState,
} from "../../../../signals/okou-page/settings/codex-device-auth.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  DeviceAuthDialogShell,
  DeviceAuthStartContent,
  DeviceAuthTerminal,
} from "./device-auth-dialog-shell.tsx";

type CodexDeviceAuthDialogState = {
  open: boolean;
  showPlanUsageNotice: boolean;
  mode: "connect" | "reconnect";
};

interface CodexDeviceAuthScopeBundle {
  dialog: CodexDeviceAuthDialogState;
  flow: CodexDeviceAuthFlowState;
  runLoadable: Loadable<boolean | null>;
  close: (signal: AbortSignal) => Promise<void>;
  run: (signal: AbortSignal) => Promise<boolean>;
}

export function PersonalCodexDeviceAuthDialog() {
  const bundle = usePersonalCodexDeviceAuthBundle();
  return <CodexDeviceAuthDialogView bundle={bundle} />;
}

function usePersonalCodexDeviceAuthBundle(): CodexDeviceAuthScopeBundle {
  const dialog = useGet(codexDeviceAuthDialogStatePersonal$);
  const flow = useGet(codexDeviceAuthFlowStatePersonal$);
  const close = useSet(closeCodexDeviceAuthDialogPersonal$);
  const run = useSet(runCodexDeviceAuthPersonal$);
  const runLoadable = useLoadable(codexDeviceAuthRunOperationPersonal$);
  return {
    dialog,
    flow,
    runLoadable,
    close,
    run,
  };
}

function CodexDeviceAuthDialogView({
  bundle,
}: {
  bundle: CodexDeviceAuthScopeBundle;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const { dialog, flow, runLoadable, close, run } = bundle;
  const title =
    dialog.mode === "reconnect"
      ? t(($) => {
          return $.settings.models.deviceAuth.codex.reconnectTitle;
        })
      : t(($) => {
          return $.settings.models.deviceAuth.codex.connectTitle;
        });

  return (
    <DeviceAuthDialogShell
      open={dialog.open}
      close={close}
      iconType="codex-oauth-token"
      title={title}
      showPlanUsageNotice={dialog.showPlanUsageNotice}
    >
      <CodexDeviceAuthBody
        flow={flow}
        runLoadable={runLoadable}
        mode={dialog.mode}
        onStart={() => {
          detach(run(pageSignal), Reason.DomCallback);
        }}
      />
    </DeviceAuthDialogShell>
  );
}

function CodexDeviceAuthBody({
  flow,
  runLoadable,
  mode,
  onStart,
}: {
  flow: CodexDeviceAuthFlowState;
  runLoadable: Loadable<boolean | null>;
  mode: "connect" | "reconnect";
  onStart: () => void;
}) {
  const brandName = useGet(brandName$);
  const { t } = useTranslation();
  const starting = runLoadable.state === "loading" && flow.status === "idle";
  if (
    !starting &&
    (runLoadable.state === "hasError" || flow.status !== "pending")
  ) {
    return (
      <DeviceAuthStartContent
        message={
          flow.status === "expired" || flow.status === "error"
            ? flow.message
            : undefined
        }
        testId="codex-device-auth-start"
        onStart={onStart}
        label={
          mode === "reconnect"
            ? t(($) => {
                return $.settings.models.deviceAuth.codex.reconnectAction;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.codex.signIn;
              })
        }
      />
    );
  }
  const session = flow.status === "pending" ? flow : null;
  return (
    <DeviceAuthTerminal
      cli="codex"
      loading={!session}
      fallback={
        <>
          <p>{codexSignInWarning}</p>
          <p>
            {t(
              ($) => {
                return $.settings.models.deviceAuth.deviceCode.instructions;
              },
              { brandName, provider: "OpenAI" },
            )}
          </p>
          <code
            className="select-all text-base font-semibold"
            data-testid="codex-device-auth-code"
          >
            {session?.verificationCode}
          </code>
        </>
      }
    >
      <div className="space-y-3">
        {session?.errorMessage && (
          <p className="text-xs text-destructive" role="alert">
            {session.errorMessage}
          </p>
        )}
        <div className="flex flex-wrap items-center justify-between gap-3">
          <p role="status" className="mr-auto text-xs text-muted-foreground">
            {t(($) => {
              return $.connectors.connectDialog.device.waiting;
            })}
          </p>
          <div className="flex items-center gap-1.5">
            <span className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.models.deviceAuth.deviceCode.label;
              })}
            </span>
            <CopyButton type="button" text={session?.verificationCode ?? ""} />
          </div>
          <a
            href={session?.browserUrl}
            target="_blank"
            rel="noopener noreferrer"
            className={buttonVariants()}
            data-testid="codex-device-auth-open"
          >
            {t(($) => {
              return $.settings.models.deviceAuth.deviceCode.openApproval;
            })}
          </a>
        </div>
      </div>
    </DeviceAuthTerminal>
  );
}
