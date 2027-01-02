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
import { GEMINI_CALLBACK } from "../../../../lib/gemini-callback.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { GeminiSignInSteps } from "./gemini-sign-in-steps.tsx";
import {
  DeviceAuthDialogShell,
  DeviceAuthStartContent,
  useOneScreenSignIn,
} from "./device-auth-dialog-shell.tsx";
import { DeviceAuthCodeForm } from "./device-auth-code-form.tsx";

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
  const oneScreen = useOneScreenSignIn();
  const { t } = useTranslation();
  const start = useLoadable(antigravitySignInStart$);
  const session = useGet(antigravitySignInSession$);
  const error = useGet(antigravitySignInError$);
  const restart = useSet(restartAntigravitySignIn$);
  const pageSignal = useGet(pageSignal$);
  if (start.state !== "loading" && (start.state === "hasError" || !session)) {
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
  const Form = oneScreen ? AntigravityCodeForm : AntigravitySignInForm;
  return <Form browserUrl={session?.browserUrl} reconnect={reconnect} />;
}

function AntigravitySignInForm({
  browserUrl,
  reconnect,
}: {
  readonly browserUrl: string | undefined;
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

function AntigravityCodeForm({
  browserUrl,
  reconnect,
}: {
  readonly browserUrl: string | undefined;
  readonly reconnect: boolean;
}) {
  const { t } = useTranslation();
  const address = useGet(antigravitySignInAddress$);
  const submission = useLoadable(antigravitySignInSubmission$);
  const error = useGet(antigravitySignInError$);
  const setAddress = useSet(setAntigravitySignInAddress$);
  const submit = useSet(submitAntigravitySignIn$);
  const pageSignal = useGet(pageSignal$);
  const hint = reconnect
    ? t(($) => {
        return $.settings.models.deviceAuth.antigravity.codeForm.reconnectHint;
      })
    : t(($) => {
        return $.settings.models.deviceAuth.antigravity.codeForm.accountHint;
      });
  return (
    <DeviceAuthCodeForm
      cli="agy"
      id="antigravity-sign-in"
      browserUrl={browserUrl}
      label={t(($) => {
        return $.settings.models.deviceAuth.antigravity.codeForm.address;
      })}
      openLabel={t(($) => {
        return $.settings.models.deviceAuth.antigravity.codeForm.openApproval;
      })}
      placeholder={`${GEMINI_CALLBACK}?…`}
      submitLabel={t(($) => {
        return $.settings.models.deviceAuth.antigravity.codeForm.submit;
      })}
      fallback={hint}
      hint={hint}
      error={
        error ??
        (submission.state === "hasError"
          ? t(($) => {
              return $.settings.models.deviceAuth.antigravity.failed;
            })
          : null)
      }
      value={address}
      submitting={submission.state === "loading"}
      onChange={setAddress}
      onSubmit={() => {
        submit("form", pageSignal);
      }}
    />
  );
}
