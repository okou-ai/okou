import { OAuthConsent, Show } from "@clerk/react";
import { cn, surfaceVariants } from "@okouai/ui";
import { Loader2 } from "lucide-react";
import type { Computed } from "ccstate";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { hideAppSkeletonOnContentReadyRef$ } from "../../signals/app-skeleton.ts";
import { resolveAuthBrandContext } from "../../signals/auth.ts";
import { mcpConsentRequest$ } from "../../signals/onboarding/mcp-consent.ts";
import { searchParams$ } from "../../signals/route.ts";
import {
  ContinueOnWeb,
  fallbackMcpClientLogo,
  McpExamples,
} from "./mcp-examples.tsx";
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
  const searchParams = useGet(searchParams$);
  const authBrand = resolveAuthBrandContext();
  // Optional onboarding data must never hold up the identity check or consent.
  const guide = useLoadable(mcpConsentRequest$);
  const request =
    verification.state === "hasData" && guide.state === "hasData"
      ? guide.data
      : null;
  const fallbackClientLogo = fallbackMcpClientLogo(
    request?.oauthClientId ?? searchParams.get("client_id"),
  );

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
              ? "max-w-lg min-[52rem]:max-w-[64rem]"
              : "max-w-[var(--okou-auth-card-max-width)]",
          )}
          data-testid="app-oauth-consent"
          ref={contentReady}
        >
          <div
            className={
              request
                ? "grid grid-cols-1 gap-y-5 min-[52rem]:grid-cols-[minmax(0,1fr)_minmax(0,25.5rem)] min-[52rem]:grid-rows-[auto_1fr] min-[52rem]:gap-x-10 min-[52rem]:gap-y-0 lg:gap-x-12"
                : undefined
            }
          >
            {request && <McpExamples request={request} />}
            <div
              className={cn(
                "min-w-0 self-start",
                request &&
                  surfaceVariants({
                    className:
                      "order-1 overflow-hidden min-[52rem]:order-none min-[52rem]:col-start-2 min-[52rem]:row-span-2 min-[52rem]:row-start-1",
                  }),
              )}
            >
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
                  oAuthApplicationLogoUrl={fallbackClientLogo}
                  fallback={<OAuthConsentLoadingFallback />}
                />
              )}
            </div>
            {request && (
              <div className="order-3 flex min-w-0 justify-center min-[52rem]:order-none min-[52rem]:col-start-1 min-[52rem]:row-start-2 min-[52rem]:items-start min-[52rem]:justify-start min-[52rem]:pt-3">
                <ContinueOnWeb />
              </div>
            )}
          </div>
        </div>
      </Show>
    </AuthShell>
  );
}
