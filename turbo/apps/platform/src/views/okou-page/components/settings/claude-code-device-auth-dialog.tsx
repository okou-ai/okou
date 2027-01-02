import { useGet, useLoadable, useSet, type Loadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";

import { brandName$ } from "../../../../signals/branding.ts";
import {
  claudeCodeDeviceAuthDialogStatePersonal$,
  claudeCodeDeviceAuthFlowStatePersonal$,
  claudeCodeDeviceAuthStartOperationPersonal$,
  closeClaudeCodeDeviceAuthDialogPersonal$,
  runClaudeCodeDeviceAuthPersonal$,
  setClaudeCodeDeviceAuthAuthorizationCodePersonal$,
  submitClaudeCodeDeviceAuthPersonal$,
  type ClaudeCodeDeviceAuthFlowState,
} from "../../../../signals/okou-page/settings/claude-code-device-auth.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  DeviceAuthCodeForm,
  DeviceAuthDialogShell,
  DeviceAuthStartContent,
} from "./device-auth-dialog-shell.tsx";

type ClaudeCodeDeviceAuthDialogState = {
  open: boolean;
  showPlanUsageNotice: boolean;
  mode: "connect" | "reconnect";
};

interface ClaudeCodeDeviceAuthScopeBundle {
  dialog: ClaudeCodeDeviceAuthDialogState;
  flow: ClaudeCodeDeviceAuthFlowState;
  startLoadable: Loadable<void | null>;
  close: (signal: AbortSignal) => Promise<void>;
  run: (signal: AbortSignal) => Promise<void>;
  submit: (signal: AbortSignal) => Promise<boolean>;
  submitting: boolean;
  setAuthorizationCode: (value: string) => void;
}

export function PersonalClaudeCodeDeviceAuthDialog() {
  const bundle = usePersonalClaudeCodeDeviceAuthBundle();
  return <ClaudeCodeDeviceAuthDialogView bundle={bundle} />;
}

function usePersonalClaudeCodeDeviceAuthBundle(): ClaudeCodeDeviceAuthScopeBundle {
  const dialog = useGet(claudeCodeDeviceAuthDialogStatePersonal$);
  const flow = useGet(claudeCodeDeviceAuthFlowStatePersonal$);
  const close = useSet(closeClaudeCodeDeviceAuthDialogPersonal$);
  const run = useSet(runClaudeCodeDeviceAuthPersonal$);
  const startLoadable = useLoadable(
    claudeCodeDeviceAuthStartOperationPersonal$,
  );
  const [submitLoadable, submit] = useLoadableSet(
    submitClaudeCodeDeviceAuthPersonal$,
  );
  const setAuthorizationCode = useSet(
    setClaudeCodeDeviceAuthAuthorizationCodePersonal$,
  );
  return {
    dialog,
    flow,
    startLoadable,
    close,
    run,
    submit,
    submitting: submitLoadable.state === "loading",
    setAuthorizationCode,
  };
}

function ClaudeCodeDeviceAuthDialogView({
  bundle,
}: {
  bundle: ClaudeCodeDeviceAuthScopeBundle;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const {
    dialog,
    flow,
    startLoadable,
    close,
    run,
    submit,
    submitting,
    setAuthorizationCode,
  } = bundle;
  const title =
    dialog.mode === "reconnect"
      ? t(($) => {
          return $.settings.models.deviceAuth.claude.reconnectTitle;
        })
      : t(($) => {
          return $.settings.models.deviceAuth.claude.connectTitle;
        });

  return (
    <DeviceAuthDialogShell
      open={dialog.open}
      close={close}
      iconType="claude-code-oauth-token"
      title={title}
      showPlanUsageNotice={dialog.showPlanUsageNotice}
    >
      <ClaudeCodeDeviceAuthBody
        flow={flow}
        startLoadable={startLoadable}
        mode={dialog.mode}
        onStart={() => {
          detach(run(pageSignal), Reason.DomCallback);
        }}
        onSubmit={() => {
          detach(submit(pageSignal), Reason.DomCallback);
        }}
        setAuthorizationCode={setAuthorizationCode}
        submitting={submitting}
      />
    </DeviceAuthDialogShell>
  );
}

function ClaudeCodeDeviceAuthBody({
  flow,
  startLoadable,
  mode,
  onStart,
  onSubmit,
  setAuthorizationCode,
  submitting,
}: {
  flow: ClaudeCodeDeviceAuthFlowState;
  startLoadable: Loadable<void | null>;
  mode: "connect" | "reconnect";
  onStart: () => void;
  onSubmit: () => void;
  setAuthorizationCode: (value: string) => void;
  submitting: boolean;
}) {
  const { t } = useTranslation();
  if (
    startLoadable.state !== "loading" &&
    (startLoadable.state === "hasError" || flow.status !== "pending")
  ) {
    return (
      <DeviceAuthStartContent
        message={flow.status === "expired" ? flow.message : undefined}
        testId="claude-code-device-auth-start"
        onStart={onStart}
        label={
          mode === "reconnect"
            ? t(($) => {
                return $.settings.models.deviceAuth.claude.reconnectAction;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.claude.signIn;
              })
        }
      />
    );
  }
  return (
    <ClaudeCodeDeviceAuthPendingForm
      flow={flow.status === "pending" ? flow : null}
      onSubmit={onSubmit}
      setAuthorizationCode={setAuthorizationCode}
      submitting={submitting}
    />
  );
}

function ClaudeCodeDeviceAuthPendingForm({
  flow,
  onSubmit,
  setAuthorizationCode,
  submitting,
}: {
  flow: Extract<ClaudeCodeDeviceAuthFlowState, { status: "pending" }> | null;
  onSubmit: () => void;
  setAuthorizationCode: (value: string) => void;
  submitting: boolean;
}) {
  const brandName = useGet(brandName$);
  const { t } = useTranslation();
  return (
    <DeviceAuthCodeForm
      cli="claude"
      id="claude-code-device-auth"
      browserUrl={flow?.browserUrl}
      label={t(($) => {
        return $.settings.models.deviceAuth.claude.authorizationCode;
      })}
      openLabel={t(($) => {
        return $.settings.models.deviceAuth.claude.openApproval;
      })}
      placeholder={t(($) => {
        return $.settings.models.deviceAuth.claude.codePlaceholder;
      })}
      submitLabel={t(($) => {
        return $.settings.models.deviceAuth.claude.submit;
      })}
      fallback={t(
        ($) => {
          return $.settings.models.deviceAuth.claude.instructions;
        },
        { brandName },
      )}
      error={flow?.errorMessage ?? null}
      value={flow?.authorizationCode ?? ""}
      submitting={submitting}
      onChange={setAuthorizationCode}
      onSubmit={onSubmit}
    />
  );
}
