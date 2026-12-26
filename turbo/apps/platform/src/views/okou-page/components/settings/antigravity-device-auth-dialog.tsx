import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import {
  antigravitySignInAddress$,
  antigravitySignInSubmission$,
  antigravitySignInDialog$,
  antigravitySignInError$,
  antigravitySignInSession$,
  antigravitySignInStart$,
  antigravitySignInStep$,
  showAntigravitySignInAddress$,
  closeAntigravitySignIn$,
  restartAntigravitySignIn$,
  setAntigravitySignInAddress$,
  submitAntigravitySignIn$,
} from "../../../../signals/okou-page/settings/antigravity-device-auth.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { GeminiSignInSteps } from "./gemini-sign-in-steps.tsx";
import {
  DeviceAuthDialogShell,
  DeviceAuthLoadingContent,
  DeviceAuthStartContent,
} from "./device-auth-dialog-shell.tsx";

export function AntigravitySignInDialog() {
  const { t } = useTranslation();
  const dialog = useGet(antigravitySignInDialog$);
  const close = useSet(closeAntigravitySignIn$);
  const title =
    dialog?.mode === "reconnect"
      ? t(($) => {
          return $.settings.models.deviceAuth.antigravity.reconnectTitle;
        })
      : t(($) => {
          return $.settings.models.deviceAuth.antigravity.connectTitle;
        });
  return (
    <DeviceAuthDialogShell
      open={dialog !== null}
      close={close}
      iconType="antigravity"
      title={title}
    >
      <AntigravitySignInBody reconnect={dialog?.mode === "reconnect"} />
    </DeviceAuthDialogShell>
  );
}

function AntigravitySignInBody({ reconnect }: { readonly reconnect: boolean }) {
  const { t } = useTranslation();
  const start = useLoadable(antigravitySignInStart$);
  const session = useGet(antigravitySignInSession$);
  const error = useGet(antigravitySignInError$);
  const restart = useSet(restartAntigravitySignIn$);
  const pageSignal = useGet(pageSignal$);
  if (start.state === "loading") {
    return (
      <DeviceAuthLoadingContent
        testId="antigravity-sign-in-loading"
        label={t(($) => {
          return $.settings.models.deviceAuth.antigravity.preparing;
        })}
      />
    );
  }
  if (start.state === "hasError" || !session) {
    return (
      <DeviceAuthStartContent
        message={
          error ??
          (start.state === "hasError"
            ? t(($) => {
                return $.settings.models.deviceAuth.antigravity.failed;
              })
            : undefined)
        }
        testId="antigravity-sign-in-start"
        onStart={() => {
          detach(restart(pageSignal), Reason.DomCallback);
        }}
        label={
          reconnect
            ? t(($) => {
                return $.settings.models.deviceAuth.antigravity.reconnectAction;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.antigravity.signIn;
              })
        }
      />
    );
  }
  return (
    <AntigravitySignInForm
      key={session.sessionToken}
      browserUrl={session.browserUrl}
      reconnect={reconnect}
    />
  );
}

function AntigravitySignInForm({
  browserUrl,
  reconnect,
}: {
  readonly browserUrl: string;
  readonly reconnect: boolean;
}) {
  const { t } = useTranslation();
  const step = useGet(antigravitySignInStep$);
  const showAddress = useSet(showAntigravitySignInAddress$);
  const address = useGet(antigravitySignInAddress$);
  const submission = useLoadable(antigravitySignInSubmission$);
  const error = useGet(antigravitySignInError$);
  const setAddress = useSet(setAntigravitySignInAddress$);
  const submit = useSet(submitAntigravitySignIn$);
  const pageSignal = useGet(pageSignal$);
  const submitting = submission.state === "loading";
  const failed = submission.state === "hasError";
  const clipboardBlocked = failed && !address.trim();
  const message =
    error ??
    (clipboardBlocked
      ? t(($) => {
          return $.settings.models.deviceAuth.antigravity.clipboardBlocked;
        })
      : failed
        ? t(($) => {
            return $.settings.models.deviceAuth.antigravity.failed;
          })
        : null);
  return (
    <form
      className="min-w-0"
      onSubmit={(event) => {
        event.preventDefault();
        if (!submitting && address.trim()) {
          submit("manual", pageSignal);
        }
      }}
    >
      <GeminiSignInSteps
        browserUrl={browserUrl}
        accountHint={
          reconnect
            ? t(($) => {
                return $.settings.models.deviceAuth.antigravity.reconnectHint;
              })
            : t(($) => {
                return $.settings.models.deviceAuth.antigravity.accountHint;
              })
        }
        notice={t(($) => {
          return $.settings.models.deviceAuth.antigravity.usageNotice;
        })}
        started={step !== "start"}
        onStart={() => {
          showAddress();
        }}
        address={address}
        onAddressChange={setAddress}
        message={message}
        manual={step === "manual" || clipboardBlocked}
        busy={submitting}
        onPaste={() => {
          if (!submitting) {
            submit("paste", pageSignal);
          }
        }}
      />
    </form>
  );
}
