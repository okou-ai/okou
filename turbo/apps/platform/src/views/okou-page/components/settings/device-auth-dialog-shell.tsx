import type { ComponentProps, ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { Button } from "@okouai/ui/components/ui/button";
import { Loader2, Terminal } from "lucide-react";

import { detach, Reason } from "../../../../signals/utils.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { signInCommands } from "../../../../lib/device-auth-terminal.ts";
import { signInTerminals } from "../../../../signals/okou-page/settings/device-auth-terminal.ts";
import { ProviderIcon } from "./provider-icons.tsx";

export function DeviceAuthDialogShell({
  open,
  close,
  iconType,
  title,
  showPlanUsageNotice,
  children,
}: {
  readonly open: boolean;
  readonly close: (signal: AbortSignal) => Promise<void>;
  readonly iconType: ComponentProps<typeof ProviderIcon>["type"];
  readonly title: ReactNode;
  readonly showPlanUsageNotice?: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          detach(close(pageSignal), Reason.DomCallback);
        }
      }}
    >
      <DialogContent
        maxWidth={820}
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <div className="flex items-center gap-3 pr-7 text-left">
            <ProviderIcon type={iconType} size={20} />
            <DialogTitle>
              <span aria-hidden="true">
                {t(($) => {
                  return $.settings.models.deviceAuth.terminalTitle;
                })}
              </span>
              <span className="sr-only">{title}</span>
            </DialogTitle>
          </div>
          {showPlanUsageNotice ? (
            <DialogDescription className="text-left mac-window:select-text">
              {t(($) => {
                return $.settings.models.deviceAuth.planUsageNotice;
              })}
            </DialogDescription>
          ) : null}
        </DialogHeader>

        {children}
      </DialogContent>
    </Dialog>
  );
}

export function DeviceAuthTerminal({
  cli,
  children,
}: {
  readonly cli: keyof typeof signInCommands;
  readonly children?: ReactNode;
}) {
  const mount = useSet(signInTerminals[cli]);
  return (
    <div
      dir="ltr"
      data-theme="dark"
      className="min-w-0 overflow-hidden rounded-xl border border-border bg-brand-charcoal font-mono text-foreground"
    >
      <div className="flex items-center gap-2 border-b border-border bg-card px-4 py-2 text-xs">
        <Terminal size={14} aria-hidden="true" />
        <code>{signInCommands[cli]}</code>
      </div>
      <div className="px-4 py-3">
        <div
          ref={mount}
          aria-hidden="true"
          className="relative min-w-0 overflow-hidden"
        />
        {children}
      </div>
    </div>
  );
}

export function DeviceAuthLoadingContent({
  testId,
  label,
}: {
  readonly testId: string;
  readonly label: ReactNode;
}) {
  return (
    <div
      className="flex items-center justify-center gap-2 py-8 text-sm text-muted-foreground"
      role="status"
      data-testid={testId}
    >
      <Loader2 size={16} className="animate-spin" />
      <span>{label}</span>
    </div>
  );
}

export function DeviceAuthStartContent({
  message,
  testId,
  label,
  onStart,
}: {
  readonly message: string | undefined;
  readonly testId: string;
  readonly label: ReactNode;
  readonly onStart: () => void;
}) {
  return (
    <div className="flex flex-col gap-3">
      {message && (
        <p className="text-sm text-destructive" role="alert">
          {message}
        </p>
      )}
      <Button
        type="button"
        variant="outline"
        onClick={onStart}
        className="w-full gap-2"
        data-testid={testId}
      >
        {label}
      </Button>
    </div>
  );
}
