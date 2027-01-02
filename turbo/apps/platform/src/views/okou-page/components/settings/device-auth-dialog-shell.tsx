import type { ComponentProps, ReactNode } from "react";
import { useGet, useLoadableState, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { cn } from "@okouai/ui";
import { Button, buttonVariants } from "@okouai/ui/components/ui/button";
import { Input } from "@okouai/ui/components/ui/input";
import { ScrollArea, ScrollBar } from "@okouai/ui/components/ui/scroll-area";
import { ArrowUpRight, Loader2, Terminal } from "lucide-react";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";

import { terminalRuntime$ } from "../../../../signals/terminal-stream.ts";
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
  variant = "terminal",
  showPlanUsageNotice,
  children,
}: {
  readonly open: boolean;
  readonly close: (signal: AbortSignal) => Promise<void>;
  readonly iconType: ComponentProps<typeof ProviderIcon>["type"];
  readonly title: ReactNode;
  readonly variant?: "terminal" | "device-code";
  readonly showPlanUsageNotice?: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  // Closing clears the session immediately. Unmount with it so the shorter
  // retry form never appears during the popup's exit animation.
  if (!open) {
    return null;
  }
  const isTerminal = variant === "terminal";
  return (
    <Dialog
      open
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          detach(close(pageSignal), Reason.DomCallback);
        }
      }}
    >
      <DialogContent
        maxWidth={isTerminal ? 820 : "md"}
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <div className="flex items-center gap-3 pr-7 text-left">
            <ProviderIcon type={iconType} size={20} />
            <DialogTitle>
              {isTerminal ? (
                <>
                  <span aria-hidden="true">
                    {t(($) => {
                      return $.settings.models.deviceAuth.terminalTitle;
                    })}
                  </span>
                  <span className="sr-only">{title}</span>
                </>
              ) : (
                title
              )}
            </DialogTitle>
          </div>
          {isTerminal || showPlanUsageNotice ? (
            <DialogDescription className="text-left mac-window:select-text">
              {isTerminal && (
                <span className="block">
                  {t(($) => {
                    return $.settings.models.deviceAuth.subscriptionScopeNotice;
                  })}
                </span>
              )}
              {showPlanUsageNotice && (
                <span className="block">
                  {t(($) => {
                    return $.settings.models.deviceAuth.planUsageNotice;
                  })}
                </span>
              )}
            </DialogDescription>
          ) : null}
        </DialogHeader>

        {children}
      </DialogContent>
    </Dialog>
  );
}

function StartingSandbox() {
  const { t } = useTranslation();
  return (
    <div role="status" className="space-y-3 text-sm text-on-filled">
      <div className="flex items-center gap-2">
        {t(($) => {
          return $.settings.models.deviceAuth.terminalStarting;
        })}
        <span
          aria-hidden="true"
          className="h-4 w-2 bg-current motion-safe:animate-pulse"
        />
      </div>
      <Skeleton className="h-2 w-2/3 bg-on-filled/10" />
      <Skeleton className="h-2 w-2/5 bg-on-filled/10" />
    </div>
  );
}

export function DeviceAuthTerminal({
  cli,
  loading,
  fallback,
  input,
  children,
}: {
  readonly cli: keyof typeof signInCommands;
  readonly loading: boolean;
  readonly fallback: ReactNode;
  readonly input?: ReactNode;
  readonly children?: ReactNode;
}) {
  const mount = useSet(signInTerminals[cli]);
  const runtimeState = useLoadableState(terminalRuntime$);
  const starting = loading || runtimeState === "loading";
  return (
    <div className="min-w-0 space-y-3">
      {/* The terminal gives up the room the form needs, so the dialog keeps its
          size when the form appears. */}
      <div className="flex h-[26rem] min-w-0 flex-col gap-3 sm:h-80">
        <div
          dir="ltr"
          data-theme="dark"
          className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden rounded-xl bg-brand-charcoal font-mono text-on-filled"
        >
          <div className="flex items-center gap-2 bg-on-filled/10 px-4 py-2 text-xs">
            <Terminal size={14} aria-hidden="true" />
            <code>{signInCommands[cli]}</code>
          </div>
          <div className="flex min-h-0 flex-1 flex-col gap-2 px-4 py-3">
            {starting ? (
              <StartingSandbox />
            ) : (
              <>
                <ScrollArea.Root className="group/transcript -mr-3 min-h-0 flex-1">
                  <ScrollArea.Viewport
                    focusable="native"
                    className="h-full pr-3"
                    onWheelCapture={(event) => {
                      // Let the browser scroll the transcript before Ghostty consumes the wheel.
                      event.stopPropagation();
                    }}
                  >
                    {/* Keep the previous canvas width from sizing the host during a resize. */}
                    <ScrollArea.Content className="@container">
                      {runtimeState === "hasData" && (
                        <div
                          ref={mount}
                          aria-hidden="true"
                          className="relative min-w-0 overflow-hidden"
                        />
                      )}
                      <div className="space-y-2 text-sm text-on-filled group-has-[canvas]/transcript:sr-only">
                        {fallback}
                      </div>
                    </ScrollArea.Content>
                  </ScrollArea.Viewport>
                  <ScrollBar />
                </ScrollArea.Root>
              </>
            )}
          </div>
        </div>
        {!starting && input}
      </div>
      {/* Reserve the real footer's height, including wrapped labels in narrow dialogs. */}
      {children && (
        <div className={starting ? "invisible" : undefined} inert={starting}>
          {children}
        </div>
      )}
    </div>
  );
}

/** Open the provider's page, paste what it returns, connect. */
export function DeviceAuthCodeForm({
  cli,
  id,
  browserUrl,
  label,
  openLabel,
  placeholder,
  submitLabel,
  fallback,
  hint,
  error,
  value,
  submitting,
  onChange,
  onSubmit,
}: {
  readonly cli: keyof typeof signInCommands;
  readonly id: string;
  readonly browserUrl: string | undefined;
  readonly label: string;
  readonly openLabel: string;
  readonly placeholder: string;
  readonly submitLabel: string;
  readonly fallback: string;
  readonly hint?: string;
  readonly error: string | null;
  readonly value: string;
  readonly submitting: boolean;
  readonly onChange: (value: string) => void;
  readonly onSubmit: () => void;
}) {
  const { t } = useTranslation();
  const message = error ?? hint;
  return (
    <form
      className="min-w-0"
      onSubmit={(event) => {
        event.preventDefault();
        onSubmit();
      }}
    >
      <DeviceAuthTerminal
        cli={cli}
        loading={!browserUrl}
        fallback={<p>{fallback}</p>}
        input={
          <div className="grid shrink-0 grid-cols-1 gap-2">
            <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-1">
              <label htmlFor={`${id}-code`} className="text-sm font-medium">
                {label}
              </label>
              <a
                href={browserUrl}
                target="_blank"
                rel="noopener noreferrer"
                className={cn(
                  buttonVariants({ variant: "link", size: "sm" }),
                  "h-auto min-w-0 whitespace-normal px-0 py-1 text-left has-[>svg]:px-0",
                )}
                data-testid={`${id}-open`}
              >
                {openLabel}
                <ArrowUpRight />
              </a>
            </div>
            {/* The message follows the field it is about, also when stacked. */}
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-[minmax(0,1fr)_auto]">
              <Input
                id={`${id}-code`}
                aria-invalid={Boolean(error)}
                aria-describedby={message ? `${id}-message` : undefined}
                value={value}
                placeholder={placeholder}
                readOnly={submitting}
                autoComplete="off"
                autoCapitalize="none"
                spellCheck={false}
                className={cn(
                  "min-w-0 select-text font-mono",
                  error && "border-destructive",
                )}
                onChange={(event) => {
                  onChange(event.target.value);
                }}
                data-testid={`${id}-code`}
              />
              <Button
                type="submit"
                className="gap-2 max-sm:order-last"
                disabled={submitting}
                data-testid={`${id}-submit`}
              >
                {submitting && <Loader2 size={14} className="animate-spin" />}
                {submitting
                  ? t(($) => {
                      return $.settings.shared.connecting;
                    })
                  : submitLabel}
              </Button>
              {message && (
                <p
                  id={`${id}-message`}
                  className={cn(
                    "text-sm sm:col-span-full mac-window:select-text",
                    error ? "text-destructive" : "text-muted-foreground",
                  )}
                  role={error ? "alert" : undefined}
                >
                  {message}
                </p>
              )}
            </div>
          </div>
        }
      />
    </form>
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
