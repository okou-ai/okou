import { cn, surfaceVariants } from "@okouai/ui";
import { Bot, Folder, Monitor, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import {
  connectorCatalogIcon,
  ConnectorIcon,
} from "../okou-page/components/settings/connector-icons.tsx";

type Example = "computer" | "agents" | "files" | "apps";

const CLIENT_TILE_CLASS = cn(
  surfaceVariants({ radius: "compact" }),
  "relative flex size-12 items-center justify-center rounded-2xl @sm:size-13",
);

const HUB_TILE_CLASS = cn(
  surfaceVariants(),
  "relative flex size-13 items-center justify-center rounded-full border-primary/25 @sm:size-14",
);

const APP_MEDALLION_CLASS = cn(
  surfaceVariants(),
  "flex items-center justify-center rounded-full",
);

function FlowCurve({
  direction,
  gradientId,
}: {
  readonly direction: "up" | "down";
  readonly gradientId: string;
}) {
  const path =
    direction === "up"
      ? "M 3 22 C 26 7, 54 7, 77 19"
      : "M 3 17 C 26 29, 54 29, 77 14";
  const startY = direction === "up" ? 22 : 17;
  const endY = direction === "up" ? 19 : 14;
  return (
    <svg
      viewBox="0 0 80 36"
      fill="none"
      aria-hidden="true"
      className="h-9 w-full overflow-visible"
    >
      <defs>
        <linearGradient
          id={gradientId}
          gradientUnits="userSpaceOnUse"
          x1="3"
          y1="18"
          x2="77"
          y2="18"
        >
          <stop
            offset="0%"
            stopColor={
              direction === "up"
                ? "hsl(var(--gray-400))"
                : "hsl(var(--primary-300))"
            }
          />
          <stop
            offset="100%"
            stopColor={
              direction === "up"
                ? "hsl(var(--primary-300))"
                : "hsl(var(--gray-400))"
            }
          />
        </linearGradient>
      </defs>
      <path
        d={path}
        stroke={`url(#${gradientId})`}
        strokeWidth="1.5"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <circle
        cx="3"
        cy={startY}
        r="2.5"
        fill="hsl(var(--card))"
        stroke={
          direction === "up"
            ? "hsl(var(--gray-400))"
            : "hsl(var(--primary-300))"
        }
        strokeWidth="1.4"
      />
      <circle
        cx="77"
        cy={endY}
        r="2.5"
        fill={
          direction === "up"
            ? "hsl(var(--primary-300))"
            : "hsl(var(--gray-400))"
        }
      />
    </svg>
  );
}

function AppsFanCurves({ gradientId }: { readonly gradientId: string }) {
  return (
    <svg
      viewBox="0 0 80 80"
      fill="none"
      aria-hidden="true"
      className="h-20 w-full overflow-visible"
    >
      <defs>
        <linearGradient
          id={gradientId}
          gradientUnits="userSpaceOnUse"
          x1="3"
          y1="40"
          x2="78"
          y2="40"
        >
          <stop offset="0%" stopColor="hsl(var(--primary-300))" />
          <stop offset="100%" stopColor="hsl(var(--gray-400))" />
        </linearGradient>
      </defs>
      <path
        d="M 3 40 C 28 40, 44 17, 78 17"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path
        d="M 3 40 C 24 40, 44 40, 66 40"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path
        d="M 3 40 C 28 40, 44 63, 78 63"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <circle
        cx="3"
        cy="40"
        r="2.5"
        fill="hsl(var(--card))"
        stroke="hsl(var(--primary-300))"
        strokeWidth="1.4"
      />
      <circle cx="78" cy="17" r="2.2" fill="hsl(var(--gray-400))" />
      <circle cx="66" cy="40" r="2.2" fill="hsl(var(--gray-400))" />
      <circle cx="78" cy="63" r="2.2" fill="hsl(var(--gray-400))" />
    </svg>
  );
}

function Destination({ example }: { readonly example: Example }) {
  if (example === "apps") {
    return (
      <div className="relative h-20 w-16 @sm:w-[68px]">
        <div
          className={`${APP_MEDALLION_CLASS} absolute top-0 right-0 size-8 @sm:size-[34px]`}
        >
          <ConnectorIcon
            icon={connectorCatalogIcon("slack")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
        <div
          className={`${APP_MEDALLION_CLASS} absolute top-1/2 left-0 z-10 size-9 -translate-y-1/2 @sm:size-10`}
        >
          <ConnectorIcon
            icon={connectorCatalogIcon("vercel")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
        <div
          className={`${APP_MEDALLION_CLASS} absolute right-0 bottom-0 size-8 @sm:size-[34px]`}
        >
          <ConnectorIcon
            icon={connectorCatalogIcon("figma")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
      </div>
    );
  }

  return (
    <div className={CLIENT_TILE_CLASS}>
      {example === "computer" && (
        <>
          <Monitor
            className="size-5 text-foreground @sm:size-6"
            strokeWidth={1.6}
            aria-hidden="true"
          />
          <span className="absolute top-2 right-2 size-2 rounded-full bg-emerald-500 ring-2 ring-card" />
        </>
      )}
      {example === "agents" && (
        <>
          <Bot
            className="size-5 text-foreground @sm:size-6"
            strokeWidth={1.6}
            aria-hidden="true"
          />
          <span className="absolute top-2 right-2 size-2 rounded-full bg-primary ring-2 ring-card" />
        </>
      )}
      {example === "files" && (
        <Folder
          className="size-5 fill-primary/15 text-foreground @sm:size-6"
          strokeWidth={1.6}
          aria-hidden="true"
        />
      )}
    </div>
  );
}

export function McpIllustration({
  client,
  logo,
  example,
  target,
}: {
  readonly client: string;
  readonly logo: string | undefined;
  readonly example: Example;
  readonly target: string;
}) {
  const { t } = useTranslation();
  const leftGradientId = `mcp-flow-${example}-left`;
  const rightGradientId = `mcp-flow-${example}-right`;

  return (
    <figure className="grid w-full max-w-[24.5rem] min-w-0 grid-cols-[minmax(0,1fr)_minmax(2rem,0.75fr)_minmax(0,1fr)_minmax(2rem,0.75fr)_minmax(0,1fr)] gap-x-1 gap-y-2 @sm:grid-cols-[minmax(0,5.25rem)_1fr_minmax(0,5.25rem)_1fr_minmax(0,5.5rem)] @sm:gap-x-1.5">
      <div
        aria-hidden="true"
        className="col-span-full grid min-h-20 grid-cols-subgrid items-center justify-items-center"
      >
        <div className={CLIENT_TILE_CLASS}>
          <div className="relative grid size-6 place-items-center @sm:size-7">
            <Terminal
              className="size-5 text-foreground @sm:size-6"
              strokeWidth={1.6}
            />
            {logo?.startsWith("https://") && (
              <img
                key={logo}
                src={logo}
                alt=""
                referrerPolicy="no-referrer"
                className="absolute inset-0 size-full bg-card object-contain"
                onError={(event) => {
                  event.currentTarget.hidden = true;
                }}
              />
            )}
          </div>
        </div>
        <FlowCurve direction="up" gradientId={leftGradientId} />
        <div className="relative">
          <span className="pointer-events-none absolute -inset-2 rounded-full bg-primary/12 blur-md dark:bg-primary/18" />
          <div className={HUB_TILE_CLASS}>
            <OkouLogomark className="size-7 text-primary @sm:size-8" />
          </div>
        </div>
        {example === "apps" ? (
          <AppsFanCurves gradientId={rightGradientId} />
        ) : (
          <FlowCurve direction="down" gradientId={rightGradientId} />
        )}
        <Destination example={example} />
      </div>
      <figcaption className="col-span-full grid grid-cols-subgrid items-start text-center text-xs leading-snug font-medium text-foreground wrap-anywhere @sm:text-[13px]">
        <bdi className="line-clamp-2" title={client}>
          {client}
        </bdi>
        <span className="col-start-3">
          {t(($) => {
            return $.auth.mcp.service;
          })}
        </span>
        <span className="col-start-5">{target}</span>
      </figcaption>
    </figure>
  );
}
