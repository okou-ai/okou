import { Button, buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui";
import { Input } from "@okouai/ui/components/ui/input";
import { useGet, useLoadable, useSet, type Loadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowUpRight, Loader2 } from "lucide-react";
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
  DeviceAuthDialogShell,
  DeviceAuthStartContent,
  DeviceAuthTerminal,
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
    <form
      className="min-w-0"
      onSubmit={(event) => {
        event.preventDefault();
        onSubmit();
      }}
    >
      <DeviceAuthTerminal
        cli="claude"
        loading={!flow}
        fallback={
          <p>
            {t(
              ($) => {
                return $.settings.models.deviceAuth.claude.instructions;
              },
              { brandName },
            )}
          </p>
        }
        input={
          <div className="grid shrink-0 grid-cols-1 gap-2">
            <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1">
              <label
                htmlFor="claude-code-device-auth-code"
                className="text-sm font-medium"
              >
                {t(($) => {
                  return $.settings.models.deviceAuth.claude.authorizationCode;
                })}
              </label>
              <a
                href={flow?.browserUrl}
                target="_blank"
                rel="noopener noreferrer"
                className={cn(
                  buttonVariants({ variant: "link", size: "sm" }),
                  "h-auto min-w-0 whitespace-normal px-0 py-1 text-left has-[>svg]:px-0",
                )}
                data-testid="claude-code-device-auth-open"
              >
                {t(($) => {
                  return $.settings.models.deviceAuth.claude.openApproval;
                })}
                <ArrowUpRight />
              </a>
            </div>
            {/* The message follows the field it is about, also when stacked. */}
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-[minmax(0,1fr)_auto]">
              <Input
                id="claude-code-device-auth-code"
                aria-invalid={Boolean(flow?.errorMessage)}
                aria-describedby={
                  flow?.errorMessage
                    ? "claude-code-device-auth-error"
                    : undefined
                }
                value={flow?.authorizationCode ?? ""}
                placeholder={t(($) => {
                  return $.settings.models.deviceAuth.claude.codePlaceholder;
                })}
                readOnly={submitting}
                autoComplete="off"
                autoCapitalize="none"
                spellCheck={false}
                className={cn(
                  "min-w-0 select-text font-mono",
                  flow?.errorMessage && "border-destructive",
                )}
                onChange={(event) => {
                  setAuthorizationCode(event.target.value);
                }}
                data-testid="claude-code-device-auth-code"
              />
              <Button
                type="submit"
                className="gap-2 max-sm:order-last"
                disabled={submitting}
                data-testid="claude-code-device-auth-submit"
              >
                {submitting && <Loader2 size={14} className="animate-spin" />}
                {submitting
                  ? t(($) => {
                      return $.settings.shared.connecting;
                    })
                  : t(($) => {
                      return $.settings.models.deviceAuth.claude.submit;
                    })}
              </Button>
              {flow?.errorMessage && (
                <p
                  id="claude-code-device-auth-error"
                  className="text-sm text-destructive sm:col-span-full"
                  role="alert"
                >
                  {flow.errorMessage}
                </p>
              )}
            </div>
          </div>
        }
      />
    </form>
  );
}
