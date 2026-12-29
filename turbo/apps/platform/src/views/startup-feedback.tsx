import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import { onboardingStatusContract } from "@okouai/api-contracts/client/onboarding";
import { userPreferencesContract } from "@okouai/api-contracts/client/user-preferences";
import { Button } from "@okouai/ui";
import { useLoadable, useSet } from "ccstate-react";
import { AlertCircle } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  fetchFailureContext,
  isNetworkRequestError,
} from "../lib/network-error.ts";
import { hideAppSkeletonOnContentReadyRef$ } from "../signals/app-skeleton.ts";
import { retryStartup$, startup$ } from "../signals/bootstrap.ts";
import { historyIndicators$ } from "../signals/chat-database/realtime.ts";
import { BrandedErrorPage } from "./components/branded-error-page.tsx";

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

function RefreshButton() {
  const { t } = useTranslation();
  const refresh = useSet(retryStartup$);
  return (
    <Button type="button" onClick={refresh}>
      {t(($) => {
        return $.global.sessionChanged.refresh;
      })}
    </Button>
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
    <BrandedErrorPage
      title={t(($) => {
        return $.global.errors.loadFailed;
      })}
      description={t(($) => {
        return $.global.errors.refreshToContinue;
      })}
    >
      <RefreshButton />
      <span ref={contentReady} hidden />
    </BrandedErrorPage>
  );
}

export function WorkspaceLoadNotice() {
  const startup = useLoadable(startup$);
  const indicators = useLoadable(historyIndicators$);
  const { t } = useTranslation();
  const failed =
    (startup.state === "hasError" && failedStartupRead(startup.error)) ||
    (indicators.state === "hasError" &&
      isNetworkRequestError(indicators.error));
  if (!failed) {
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
        {t(($) => {
          return $.global.errors.loadFailed;
        })}
      </span>
      <RefreshButton />
    </div>
  );
}
