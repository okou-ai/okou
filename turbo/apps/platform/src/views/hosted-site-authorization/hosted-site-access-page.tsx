import { Button, buttonVariants } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactHomePath } from "@okouai/core/artifact-referral";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowLeft, ArrowRightLeft, LogIn } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { HostedSiteAccessReason } from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  hostedSiteAccessTitle,
  hostedSiteSignInUrl,
} from "../../lib/hosted-site-access.ts";
import { currentUserInfo$ } from "../../signals/auth.ts";
import { BRAND_NAME } from "../../signals/branding.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { switchHostedSiteAccount$ } from "../../signals/hosted-site-account.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { shellDocumentAttributesRef$ } from "../../signals/theme.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { SiteAccountPicker } from "./site-account-picker.tsx";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { ResourceAccessCard } from "../components/resource-access-card.tsx";

function useHostedSiteAccessDescription(
  reason: HostedSiteAccessReason,
  signedIn: boolean,
): string {
  const { t } = useTranslation();
  return reason === "authenticate"
    ? signedIn
      ? t(($) => {
          return $.artifacts.access.websiteAuthenticationSignedInDescription;
        })
      : t(($) => {
          return $.artifacts.access.websiteAuthenticationDescription;
        })
    : reason === "expired"
      ? t(($) => {
          return $.artifacts.access.sessionExpiredDescription;
        })
      : reason === "unavailable"
        ? t(($) => {
            return $.artifacts.access.websiteUnavailableDescription;
          })
        : signedIn
          ? t(($) => {
              return $.artifacts.access.signedInDescription;
            })
          : t(($) => {
              return $.artifacts.access.description;
            });
}

export function HostedSiteAccessCard({
  target,
  reason,
  standalone = false,
}: {
  readonly target: URL | null;
  readonly reason: HostedSiteAccessReason;
  readonly standalone?: boolean;
}) {
  const { t } = useTranslation();
  const current = useLastLoadable(currentUserInfo$);
  const user = current.state === "hasData" ? current.data : undefined;
  const features = useLastLoadable(featureSwitches$);
  const pageSignal = useGet(pageSignal$);
  const [switching, switchAccount] = useLoadableSet(switchHostedSiteAccount$);
  const busy =
    switching.state === "loading" ||
    (switching.state === "hasData" && switching.data === "redirecting");
  const email = user?.primaryEmailAddress?.emailAddress;
  const error =
    switching.state === "hasError"
      ? t(($) => {
          return $.artifacts.access.switchAccountFailed;
        })
      : undefined;
  function onSwitch(sessionId: string | null) {
    detach(switchAccount(sessionId, pageSignal), Reason.DomCallback);
  }
  if (standalone && target && reason === "denied") {
    if (current.state === "loading" || (user && features.state === "loading")) {
      return (
        <div className="flex min-h-full items-center justify-center bg-background px-5">
          <LoadingSkeleton
            className="max-w-[366px]"
            count={1}
            label={t(($) => {
              return $.auth.loading;
            })}
          />
        </div>
      );
    }
    if (
      user &&
      features.state === "hasData" &&
      features.data[FeatureSwitchKey.HostedSiteAccountSwitch]
    ) {
      return (
        <SiteAccountPicker
          target={target}
          email={email}
          busy={busy}
          error={error}
          onSwitch={onSwitch}
        />
      );
    }
  }
  return (
    <SiteAccessNotice
      target={target}
      reason={reason}
      standalone={standalone}
      signedIn={Boolean(user)}
      email={email}
      busy={busy}
      error={error}
      onSwitch={() => {
        onSwitch(null);
      }}
    />
  );
}

function SiteAccessNotice({
  target,
  reason,
  standalone,
  signedIn,
  email,
  busy,
  error,
  onSwitch,
}: {
  readonly target: URL | null;
  readonly reason: HostedSiteAccessReason;
  readonly standalone: boolean;
  readonly signedIn: boolean;
  readonly email: string | undefined;
  readonly busy: boolean;
  readonly error: string | undefined;
  readonly onSwitch: () => void;
}) {
  const { t } = useTranslation();
  const title = hostedSiteAccessTitle(reason);
  const description = useHostedSiteAccessDescription(reason, signedIn);
  const showAuthorizationLink =
    reason === "authenticate" ||
    reason === "expired" ||
    (reason === "denied" && !signedIn);
  return (
    <div className="h-full overflow-y-auto">
      <ResourceAccessCard
        title={title}
        description={description}
        help={
          reason === "denied"
            ? t(($) => {
                return $.artifacts.access.help;
              })
            : undefined
        }
        email={email}
        error={error}
      >
        {target && showAuthorizationLink && (
          <a
            href={hostedSiteSignInUrl(target)}
            className={buttonVariants({
              variant: signedIn ? "outline" : "default",
            })}
          >
            {!signedIn && <LogIn aria-hidden />}
            {signedIn
              ? t(($) => {
                  return $.artifacts.access.continue;
                })
              : t(($) => {
                  return $.artifacts.access.signIn;
                })}
          </a>
        )}
        {target && standalone && !showAuthorizationLink && (
          <a
            href={target.href}
            className={buttonVariants({ variant: "neutral" })}
          >
            {t(($) => {
              return $.artifacts.library.retry;
            })}
          </a>
        )}
        {signedIn && reason !== "unavailable" && (
          <Button
            variant="outline"
            disabled={busy}
            aria-busy={busy}
            onClick={onSwitch}
          >
            <ArrowRightLeft aria-hidden />
            {t(($) => {
              return $.artifacts.access.switchAccount;
            })}
          </Button>
        )}
      </ResourceAccessCard>
    </div>
  );
}

export function HostedSiteAccessPage({
  target,
  reason,
}: {
  readonly target: URL | null;
  readonly reason: HostedSiteAccessReason;
}) {
  const { t } = useTranslation();
  const mountRef = useSet(shellDocumentAttributesRef$);
  return (
    <div
      ref={mountRef}
      className="flex h-dvh min-h-0 flex-col overflow-hidden bg-background text-foreground"
    >
      <header className="relative z-10 flex h-14 shrink-0 items-center gap-3 border-b border-border/70 bg-background px-3 sm:gap-4 sm:px-6">
        <a
          href={artifactHomePath("hosted_logo")}
          aria-label={BRAND_NAME}
          className="shrink-0 text-foreground hover:opacity-70"
        >
          <ProductBrandMark size="small" />
        </a>
        <h1 className="min-w-0 flex-1 truncate text-sm font-medium">
          {t(($) => {
            return $.artifacts.templates.website;
          })}
        </h1>
        <a
          href={artifactHomePath("hosted_back")}
          className={buttonVariants({ variant: "quiet", size: "sm" })}
        >
          <ArrowLeft aria-hidden />
          {t(
            ($) => {
              return $.artifacts.access.backToBrand;
            },
            { brandName: BRAND_NAME },
          )}
        </a>
      </header>
      <main className="min-h-0 flex-1 overflow-y-auto bg-muted/30">
        <HostedSiteAccessCard target={target} reason={reason} standalone />
      </main>
    </div>
  );
}
