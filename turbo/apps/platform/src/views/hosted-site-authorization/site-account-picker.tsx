import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
} from "@okouai/ui";
import { ChevronDown, Loader2, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import {
  useAccountSessions,
  type SessionAccount,
} from "../components/account-sessions.ts";
import { UserAvatar } from "../components/avatar.tsx";

const accountArt = platformStaticAssetUrl(
  "views/hosted-site-authorization/switch-account-066670a6bbc4.webp",
);

function SiteAccountChoice({
  account,
  busy,
  onSwitch,
}: {
  readonly account: SessionAccount;
  readonly busy: boolean;
  readonly onSwitch: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem
      className="gap-3 px-3"
      disabled={busy}
      onClick={() => {
        onSwitch(account.sessionId);
      }}
    >
      <span aria-hidden>
        <UserAvatar
          name={account.name}
          imageUrl={account.imageUrl}
          initial={account.initial}
          size="md+"
        />
      </span>
      <span className="min-w-0 flex-1">
        <span className="block truncate">{account.name}</span>
        <bdi className="block whitespace-normal text-xs font-normal leading-5 text-muted-foreground [overflow-wrap:anywhere]">
          {account.email}
        </bdi>
      </span>
      <span className="shrink-0 text-xs text-muted-foreground">
        {t(($) => {
          return $.artifacts.access.switchAction;
        })}
      </span>
    </DropdownMenuItem>
  );
}

export function SiteAccountPicker({
  target,
  email,
  busy,
  error,
  onSwitch,
}: {
  readonly target: URL;
  readonly email: string | undefined;
  readonly busy: boolean;
  readonly error: string | undefined;
  readonly onSwitch: (sessionId: string | null) => void;
}) {
  const { t } = useTranslation();
  const { accounts } = useAccountSessions();
  const alternatives = accounts.filter((account) => {
    return !account.isActive;
  });
  return (
    <div className="flex min-h-full items-center justify-center bg-background px-5 py-8">
      <div className="w-full min-w-0 max-w-[366px] text-center">
        <img
          src={accountArt}
          alt=""
          width={432}
          height={430}
          className="mx-auto mb-4 size-32 object-contain sm:size-36"
        />
        <h2 className="text-2xl font-semibold leading-8 tracking-tight">
          {t(($) => {
            return $.artifacts.access.tryAnotherAccount;
          })}
        </h2>
        <p className="mt-2 text-sm leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">
          {email ? (
            <>
              <bdi className="font-medium text-foreground">{email}</bdi>{" "}
              {t(($) => {
                return $.artifacts.access.websiteAccessDenied;
              })}
            </>
          ) : (
            t(($) => {
              return $.artifacts.access.websiteTitle;
            })
          )}
        </p>
        <div className="mt-6 flex flex-col gap-1.5">
          {alternatives.length > 0 && (
            <DropdownMenu>
              <DropdownMenuTrigger
                disabled={busy}
                render={<Button size="lg" className="w-full" />}
              >
                {t(($) => {
                  return $.artifacts.access.switchAccount;
                })}
                <ChevronDown aria-hidden />
              </DropdownMenuTrigger>
              <DropdownMenuContent className="w-(--anchor-width)">
                {alternatives.map((account) => {
                  return (
                    <SiteAccountChoice
                      key={account.sessionId}
                      account={account}
                      busy={busy}
                      onSwitch={onSwitch}
                    />
                  );
                })}
              </DropdownMenuContent>
            </DropdownMenu>
          )}
          <Button
            size="lg"
            variant={alternatives.length ? "quiet" : "default"}
            className={cn(
              "w-full whitespace-normal",
              alternatives.length > 0 && "gap-1.5 text-[13px]",
            )}
            disabled={busy}
            onClick={() => {
              onSwitch(null);
            }}
          >
            <Plus aria-hidden />
            {t(($) => {
              return $.artifacts.access.signInAnotherAccount;
            })}
          </Button>
        </div>
        <div className="mt-4 flex min-h-8 flex-wrap items-center justify-center gap-x-1 text-xs leading-5 text-muted-foreground">
          {busy ? (
            <span role="status" className="inline-flex items-center gap-2">
              <Loader2 aria-hidden className="size-4 animate-spin" />
              {t(($) => {
                return $.artifacts.access.switchingAccount;
              })}
            </span>
          ) : error ? (
            <span role="alert" className="text-destructive">
              {error}
            </span>
          ) : (
            <>
              {t(($) => {
                return $.artifacts.access.accessGranted;
              })}
              <a
                href={target.href}
                className="inline-flex min-h-7 items-center px-1 underline decoration-border underline-offset-4 hover:text-foreground"
              >
                {t(($) => {
                  return $.artifacts.library.retry;
                })}
              </a>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
