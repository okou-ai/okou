import { Button, buttonVariants } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactHomePath } from "@okouai/core/artifact-referral";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowLeft, ArrowRightLeft, LogIn, Plus } from "lucide-react";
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
import {
  useAccountSessions,
  type SessionAccount,
} from "../components/account-sessions.ts";
import { UserAvatar } from "../components/avatar.tsx";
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

function SiteAccountChoice({
  account,
  disabled,
  onClick,
}: {
  readonly account: SessionAccount;
  readonly disabled: boolean;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Button
      variant="outline"
      className="h-auto w-full min-w-0 gap-3 px-3 py-2 text-left"
      disabled={disabled}
      onClick={onClick}
    >
      <span className="sr-only">
        {t(($) => {
          return $.artifacts.access.switchAccount;
        })}
      </span>
      <UserAvatar
        name={account.name}
        imageUrl={account.imageUrl}
        initial={account.initial}
      />
      <span className="min-w-0 flex-1">
        <span className="block truncate">{account.name}</span>
        <span className="block truncate text-xs font-normal text-muted-foreground">
          {account.email}
        </span>
      </span>
      <ArrowRightLeft aria-hidden />
    </Button>
  );
}

function useSiteAccounts(
  reason: HostedSiteAccessReason,
  target: URL | null,
  standalone: boolean,
  signedIn: boolean,
) {
  const { accounts } = useAccountSessions();
  const features = useLastResolved(featureSwitches$);
  return standalone &&
    target &&
    signedIn &&
    reason === "denied" &&
    features?.[FeatureSwitchKey.HostedSiteAccountSwitch]
    ? accounts.filter((account) => {
        return !account.isActive;
      })
    : [];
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
  const user = useLastResolved(currentUserInfo$);
  const pageSignal = useGet(pageSignal$);
  const [switching, switchAccount] = useLoadableSet(switchHostedSiteAccount$);
  const alternatives = useSiteAccounts(
    reason,
    target,
    standalone,
    Boolean(user),
  );
  const busy = switching.state === "loading";
  const title = hostedSiteAccessTitle(reason);
  const description = useHostedSiteAccessDescription(reason, Boolean(user));
  const showAuthorizationLink =
    reason === "authenticate" ||
    reason === "expired" ||
    (reason === "denied" && !user);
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
        email={user?.primaryEmailAddress?.emailAddress}
        error={
          switching.state === "hasError"
            ? t(($) => {
                return $.artifacts.access.switchAccountFailed;
              })
            : undefined
        }
      >
        {alternatives.map((account) => {
          return (
            <SiteAccountChoice
              key={account.sessionId}
              account={account}
              disabled={busy}
              onClick={() => {
                detach(
                  switchAccount(account.sessionId, pageSignal),
                  Reason.DomCallback,
                );
              }}
            />
          );
        })}
        {target && showAuthorizationLink && (
          <a
            href={hostedSiteSignInUrl(target)}
            className={buttonVariants({
              variant: user ? "outline" : "default",
            })}
          >
            {!user && <LogIn aria-hidden />}
            {user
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
        {user && reason !== "unavailable" && (
          <Button
            variant="outline"
            disabled={busy}
            aria-busy={busy}
            onClick={() => {
              detach(switchAccount(null, pageSignal), Reason.DomCallback);
            }}
          >
            {alternatives.length ? (
              <>
                <Plus aria-hidden />
                {t(($) => {
                  return $.settings.accountMenu.addAccount;
                })}
              </>
            ) : (
              <>
                <ArrowRightLeft aria-hidden />
                {t(($) => {
                  return $.artifacts.access.switchAccount;
                })}
              </>
            )}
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
