import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { ReactNode } from "react";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { Loader2, Minus, Plug, UserRound } from "lucide-react";
import { buttonVariants, cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { Link } from "../router/link.tsx";
import {
  ConnectorReturnLink,
  ProductBrandMarkLink,
} from "./directed-shared.tsx";
import { ConnectActionGroup, PageShell } from "./connect-page-shell.tsx";

type ConnectionStatus = "idle" | "loading" | "success" | "error" | "cancelled";

export const CONNECTOR_ICON_SIZE = 38;

function ConnectionIcons({
  icon,
  status,
}: {
  readonly icon: ReactNode;
  readonly status: ConnectionStatus;
}) {
  const tile =
    "grid size-14.5 place-items-center rounded-[17px] border border-border bg-card shadow-surface";
  const colors =
    status === "success"
      ? {
          outer: "fill-[#c5e4d9] dark:fill-[#376256]",
          middle: "fill-[#91d7bb] dark:fill-[#448b70]",
          inner: "fill-[#5cbe99] dark:fill-[#57ad89]",
          disc: "fill-[#daf7e9] dark:fill-[#143f34]",
        }
      : status === "error"
        ? {
            outer: "fill-destructive/20",
            middle: "fill-destructive/40",
            inner: "fill-destructive/60",
            disc: "fill-destructive/10",
          }
        : {
            outer: "fill-[#dedbd8] dark:fill-[#524f4d]",
            middle: "fill-[#c7c4c0] dark:fill-[#6c6966]",
            inner: "fill-[#aba9a6] dark:fill-[#93918c]",
            disc: "fill-[#f4f2f0] dark:fill-[#423f3b]",
          };
  const PendingIcon =
    status === "loading" ? Loader2 : status === "cancelled" ? Minus : UserRound;
  return (
    <div className="flex h-17.5 items-center">
      <div className={tile}>
        <OkouLogomark className="size-7.5 text-foreground" />
      </div>
      <svg width="84" height="64" viewBox="-42 -32 84 64" aria-hidden>
        <g className={colors.outer}>
          <circle cx="-36" r="1.65" />
          <circle cx="36" r="1.65" />
        </g>
        <g className={colors.middle}>
          <circle cx="-28.5" r="1.65" />
          <circle cx="28.5" r="1.65" />
        </g>
        <g className={colors.inner}>
          <circle cx="-21" r="1.65" />
          <circle cx="21" r="1.65" />
        </g>
        <circle r="15" className={colors.disc} />
        {status === "success" ? (
          <path
            className="fill-[#00855c] dark:fill-[#65e0ad]"
            transform="translate(0 -0.12) scale(0.97)"
            d="M-7.75 1.12C-8.37 .51 -8.37 -.46 -7.77 -1.09C-7.15 -1.73 -6.14 -1.74 -5.51 -1.13L-2.05 2.21L5.55 -5.29C6.14 -5.87 7.1 -5.87 7.7 -5.29C8.31 -4.69 8.33 -3.74 7.76 -3.11L-.78 5.54C-1.48 6.25 -2.58 6.25 -3.29 5.56Z"
          />
        ) : status === "error" ? (
          <path
            className="fill-destructive"
            d="M-2-6a2 2 0 0 1 4 0l-.4 7a1.6 1.6 0 0 1-3.2 0Zm2 10a2 2 0 1 0 0 4 2 2 0 1 0 0-4Z"
          />
        ) : (
          <PendingIcon
            x={-8}
            y={-8}
            size={16}
            strokeWidth={2.25}
            className={cn(
              "text-[#64615f] dark:text-[#e2dfd9]",
              status === "loading" && "motion-safe:animate-spin",
            )}
          />
        )}
      </svg>
      <div className={cn(tile, "relative [&:has(img[hidden])>svg]:block")}>
        {icon}
        <Plug
          size={30}
          className={cn("absolute text-muted-foreground", icon && "hidden")}
          aria-hidden
        />
      </div>
    </div>
  );
}

export function ConnectorFlowCard({
  connectorSlug,
  connectorIcon,
  iconContent,
  status,
  title,
  description,
  children,
}: {
  readonly connectorSlug?: ConnectorSlug | null;
  readonly connectorIcon?: PublicConnectorCatalogIcon | undefined;
  readonly iconContent?: ReactNode;
  readonly status: ConnectionStatus;
  readonly title: string;
  readonly description?: ReactNode;
  readonly children: ReactNode;
}) {
  const icon =
    connectorIcon ??
    (connectorSlug && !iconContent
      ? connectorCatalogIcon(connectorSlug)
      : undefined);
  return (
    <PageShell brand={<ProductBrandMarkLink />}>
      <div
        className="flex w-full flex-col items-center gap-4 text-center wrap-anywhere"
        aria-live="polite"
      >
        <ConnectionIcons
          status={status}
          icon={
            iconContent ??
            (icon && (
              <ConnectorIcon
                icon={icon}
                size={CONNECTOR_ICON_SIZE}
                loading="eager"
              />
            ))
          }
        />
        <div className="w-full space-y-2">
          <h1 className="text-[22px] leading-[1.28] font-semibold tracking-[-0.035em] text-balance text-foreground max-[390px]:text-xl [&:lang(zh)]:tracking-[-0.02em]">
            {title}
          </h1>
          {description && (
            <p
              className="text-sm leading-relaxed text-balance text-muted-foreground"
              role={status === "error" ? "alert" : undefined}
            >
              {description}
            </p>
          )}
        </div>
      </div>
      {children}
    </PageShell>
  );
}

export function ConnectorFlowActions({
  threadId = null,
  primary,
  secondary,
}: {
  readonly threadId?: string | null;
  readonly primary?: ReactNode;
  readonly secondary?: ReactNode;
}) {
  const back = (
    <ConnectorReturnLink threadId={threadId} secondary={Boolean(primary)} />
  );
  return (
    <ConnectActionGroup
      primary={primary || back}
      secondary={
        primary ? (
          <div className="flex flex-wrap items-center justify-center gap-x-2">
            {back}
            {secondary}
          </div>
        ) : (
          secondary
        )
      }
    />
  );
}

// A callback or expired action cannot replay the original authorization.
// Let the member choose an account in the directory for a fresh attempt.
export function ConnectorRetryLink({ slug }: { readonly slug: string | null }) {
  const { t } = useTranslation();
  const searchParams = slug
    ? new URLSearchParams({ keywords: slug })
    : new URLSearchParams({ scope: "custom" });
  return (
    <Link
      pathname="/connectors"
      options={{ searchParams }}
      className={buttonVariants()}
    >
      {t(($) => {
        return $.connectors.actions.reconnect;
      })}
    </Link>
  );
}
