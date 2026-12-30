import { OAuthConsent, Show } from "@clerk/react";
import { cn, surfaceVariants } from "@okouai/ui";
import { Loader2 } from "lucide-react";
import type { Computed } from "ccstate";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { hideAppSkeletonOnContentReadyRef$ } from "../../signals/app-skeleton.ts";
import { resolveAuthBrandContext } from "../../signals/auth.ts";
import { mcpConsentRequest$ } from "../../signals/onboarding/mcp-consent.ts";
import { McpExamples, ContinueOnWeb } from "./mcp-examples.tsx";
import { theme$ } from "../../signals/theme.ts";
import { AuthV1LoadError } from "../auth-v1/auth-v1-load-error.tsx";
import { AuthShell } from "../auth/auth-shell.tsx";
import { getClerkOAuthConsentAppearance } from "../auth-v1/clerk-auth-appearance.ts";

function OAuthConsentLoadingFallback() {
  const { t } = useTranslation();
  return (
    <div
      className="flex items-center justify-center py-16 text-muted-foreground"
      role="status"
    >
      <Loader2 className="animate-spin" size={20} aria-hidden="true" />
      <span className="sr-only">
        {t(($) => {
          return $.auth.loading;
        })}
      </span>
    </div>
  );
}

export function OAuthConsentPage({
  loadingRef,
  verification$,
}: {
  readonly loadingRef: (node: HTMLDivElement | null) => void;
  readonly verification$: Computed<Promise<boolean>>;
}) {
  const verification = useLoadable(verification$);
  const contentReady = useSet(hideAppSkeletonOnContentReadyRef$);
  const theme = useGet(theme$);
  const authBrand = resolveAuthBrandContext();
  // Optional onboarding data must never hold up the identity check or consent.
  const guide = useLoadable(mcpConsentRequest$);
  const request =
    verification.state === "hasData" && guide.state === "hasData"
      ? guide.data
      : null;

  if (
    verification.state === "hasError" ||
    (verification.state === "hasData" && !verification.data)
  ) {
    return <AuthV1LoadError />;
  }

  return (
    <AuthShell authBrand={authBrand} split={Boolean(request)}>
      <Show when="signed-in">
        <div
          className={cn(
            "relative w-[var(--okou-auth-card-page-width)] shrink-0",
            request
              ? "max-w-lg min-[52rem]:max-w-5xl"
              : "max-w-[var(--okou-auth-card-max-width)]",
          )}
          data-testid="app-oauth-consent"
          ref={contentReady}
        >
          <div
            className={
              request
                ? surfaceVariants({
                    className:
                      "grid grid-cols-1 overflow-hidden min-[52rem]:grid-cols-2 min-[52rem]:grid-rows-[1fr_auto]",
                  })
                : undefined
            }
          >
            {request && <McpExamples request={request} />}
            <div className="min-w-0 self-center min-[52rem]:row-span-2">
              {verification.state === "loading" ? (
                <div ref={loadingRef}>
                  <OAuthConsentLoadingFallback />
                </div>
              ) : (
                <OAuthConsent
                  appearance={getClerkOAuthConsentAppearance(
                    authBrand.homeUrl,
                    theme,
                    Boolean(request),
                  )}
                  fallback={<OAuthConsentLoadingFallback />}
                />
              )}
            </div>
            {request && (
              <div className="flex justify-center border-t border-border bg-gray-50 px-4 py-3 min-[52rem]:border-t-0 min-[52rem]:border-r min-[52rem]:pb-6">
                <ContinueOnWeb />
              </div>
            )}
          </div>
        </div>
      </Show>
    </AuthShell>
  );
}
