import type { ComponentProps, ReactNode } from "react";
import {
  useGet,
  useLastResolved,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn } from "@okouai/ui";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { Button } from "@okouai/ui/components/ui/button";
import { ScrollArea, ScrollBar } from "@okouai/ui/components/ui/scroll-area";
import { Terminal } from "lucide-react";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";

import { featureSwitches$ } from "../../../../signals/external/feature-switch.ts";
import { terminalRuntime$ } from "../../../../signals/terminal-stream.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { signInCommands } from "../../../../lib/device-auth-terminal.ts";
import { signInTerminals } from "../../../../signals/okou-page/settings/device-auth-terminal.ts";
import { ProviderIcon } from "./provider-icons.tsx";

/** The one-screen sign-in ships with the Builder onboarding. */
export function useOneScreenSignIn(): boolean {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.DeveloperTaskOnboarding
    ] === true
  );
}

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
  const oneScreen = useOneScreenSignIn();
  // Closing clears the session immediately. Unmount with it so the shorter
  // retry form never appears during the popup's exit animation.
  if (!open) {
    return null;
  }
  const isTerminal = variant === "terminal";
  const scopeNotice = isTerminal
    ? t(($) => {
        return $.settings.models.deviceAuth.subscriptionScopeNotice;
      })
    : null;
  const scopeFirst = oneScreen && scopeNotice;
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
          {scopeFirst || showPlanUsageNotice ? (
            <DialogDescription className="text-left mac-window:select-text">
              {scopeFirst && <span className="block">{scopeNotice}</span>}
              {showPlanUsageNotice &&
                t(($) => {
                  return $.settings.models.deviceAuth.planUsageNotice;
                })}
            </DialogDescription>
          ) : null}
        </DialogHeader>

        {children}
        {scopeNotice && !scopeFirst ? (
          <p className="text-xs leading-5 text-muted-foreground mac-window:select-text">
            {scopeNotice}
          </p>
        ) : null}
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

function SignInTranscript({
  cli,
  fallback,
}: {
  readonly cli: keyof typeof signInCommands;
  readonly fallback: ReactNode;
}) {
  const mount = useSet(signInTerminals[cli]);
  const runtimeState = useLoadableState(terminalRuntime$);
  return (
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
  const oneScreen = useOneScreenSignIn();
  const runtimeState = useLoadableState(terminalRuntime$);
  const starting = loading || runtimeState === "loading";
  const terminal = (
    <div
      dir="ltr"
      data-theme="dark"
      className={cn(
        "flex min-w-0 flex-col overflow-hidden rounded-xl bg-brand-charcoal font-mono",
        oneScreen
          ? "min-h-0 flex-1 text-on-filled"
          : "h-[26rem] border border-border text-foreground sm:h-80",
      )}
    >
      <div
        className={cn(
          "flex items-center gap-2 px-4 py-2 text-xs",
          oneScreen ? "bg-on-filled/10" : "border-b border-border bg-card",
        )}
      >
        <Terminal size={14} aria-hidden="true" />
        <code>{signInCommands[cli]}</code>
      </div>
      <div className="flex min-h-0 flex-1 flex-col gap-2 px-4 py-3">
        {starting ? (
          <StartingSandbox />
        ) : (
          <>
            <SignInTranscript cli={cli} fallback={fallback} />
            {!oneScreen && input}
          </>
        )}
      </div>
    </div>
  );
  return (
    <div className="min-w-0 space-y-3">
      {oneScreen ? (
        // The terminal gives up the room the form needs, so the dialog keeps
        // its size when the form appears.
        <div className="flex h-[26rem] min-w-0 flex-col gap-3 sm:h-80">
          {terminal}
          {!starting && input}
        </div>
      ) : (
        terminal
      )}
      {/* Reserve the real footer's height, including wrapped labels in narrow dialogs. */}
      {children && (
        <div className={starting ? "invisible" : undefined} inert={starting}>
          {children}
        </div>
      )}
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
