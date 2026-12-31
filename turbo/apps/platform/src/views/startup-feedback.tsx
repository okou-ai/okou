import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import { onboardingStatusContract } from "@okouai/api-contracts/client/onboarding";
import { userPreferencesContract } from "@okouai/api-contracts/client/user-preferences";
import { RefreshButton } from "./components/refresh-button.tsx";
import { useLoadable, useSet } from "ccstate-react";
import { AlertCircle } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  fetchFailureContext,
  isNetworkRequestError,
} from "../lib/network-error.ts";
import { platformStaticAssetUrl } from "../lib/static-assets.ts";
import { hideAppSkeletonOnContentReadyRef$ } from "../signals/app-skeleton.ts";
import { startup$ } from "../signals/bootstrap.ts";
import { historyIndicators$ } from "../signals/chat-database/realtime.ts";
import { realtimeStartup$ } from "../signals/realtime.ts";
import { isAbortError } from "../signals/utils.ts";
import { OkouLogomark } from "./components/okou-logomark.tsx";

const reconnectImage = platformStaticAssetUrl(
  "views/okou-page/assets/startup-reconnect-b0e3d5e8694f.webp",
);

function failedStartupRead(error: unknown) {
  const failure = fetchFailureContext(error);
  return (
    failure &&
    "operation" in failure &&
    (failure.operation === userPreferencesContract.get.path ||
      failure.operation === onboardingStatusContract.getStatus.path ||
      failure.operation === chatThreadsContract.indicators.path)
  );
}

export function StartupError({ fallback }: { readonly fallback?: ReactNode }) {
  const startup = useLoadable(startup$);
  const contentReady = useSet(hideAppSkeletonOnContentReadyRef$);
  const { t } = useTranslation();
  if (startup.state !== "hasError") {
    return null;
  }
  if (!failedStartupRead(startup.error)) {
    return fallback ?? null;
  }
  return (
    <main className="fixed inset-0 flex h-viewport flex-col items-center overflow-y-auto bg-background pt-safe-offset-6 pr-safe-offset-6 pb-safe-offset-6 pl-safe-offset-6">
      <div
        role="alert"
        className="my-auto flex w-full max-w-md shrink-0 flex-col items-center text-center"
      >
        {/* The same outage can block the artwork. Keep the inline mark until
            the illustration loads, without moving the refresh action. */}
        <div
          aria-hidden="true"
          className="flex size-52 max-h-[30svh] max-w-[30svh] items-center justify-center rounded-full bg-illustration-canvas sm:size-60 dark:bg-illustration-canvas/20"
        >
          <img
            hidden
            src={reconnectImage}
            alt=""
            width={720}
            height={592}
            className="peer h-[90%] w-auto max-w-none shrink-0"
            onLoad={(event) => {
              event.currentTarget.hidden = false;
            }}
          />
          <OkouLogomark className="h-2/5 text-primary peer-[:not([hidden])]:hidden" />
        </div>
        <h1 className="mt-6 text-2xl font-semibold tracking-tight text-balance text-foreground sm:text-3xl">
          {t(($) => {
            return $.global.errors.loadFailed;
          })}
        </h1>
        <p className="mt-2 max-w-sm text-base leading-6 text-balance text-muted-foreground">
          {t(($) => {
            return $.global.errors.refreshToContinue;
          })}
        </p>
        <RefreshButton fullPage />
        <span ref={contentReady} hidden />
      </div>
    </main>
  );
}

export function WorkspaceLoadNotice() {
  const startup = useLoadable(startup$);
  const indicators = useLoadable(historyIndicators$);
  const realtime = useLoadable(realtimeStartup$);
  const { t } = useTranslation();
  const failed =
    (startup.state === "hasError" && failedStartupRead(startup.error)) ||
    (indicators.state === "hasError" &&
      isNetworkRequestError(indicators.error));
  const paused = realtime.state === "hasError" && !isAbortError(realtime.error);
  if (!failed && !paused) {
    return null;
  }
  return (
    <div
      role="alert"
      className="flex shrink-0 items-center justify-center gap-3 border-b border-border bg-muted px-4 py-2 text-sm"
    >
      <AlertCircle
        aria-hidden="true"
        size={18}
        className="shrink-0 text-destructive"
      />
      <span>
        {failed
          ? t(($) => {
              return $.global.errors.loadFailed;
            })
          : t(($) => {
              return $.agentContext.liveUpdatesPaused;
            })}
      </span>
      <RefreshButton />
    </div>
  );
}
