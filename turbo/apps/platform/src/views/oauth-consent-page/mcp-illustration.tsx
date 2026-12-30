import { cn, surfaceVariants } from "@okouai/ui";
import { Bot, Folder, Monitor, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import {
  connectorCatalogIcon,
  ConnectorIcon,
} from "../okou-page/components/settings/connector-icons.tsx";

type Example = "computer" | "agents" | "files" | "apps";

const NODE_CIRCLE_CLASS = cn(
  surfaceVariants(),
  "flex size-12 items-center justify-center rounded-full @sm:size-13",
);

const APP_CIRCLE_CLASS = cn(
  surfaceVariants(),
  "flex size-8 items-center justify-center rounded-full @sm:size-9",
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
      ? "M 3 21 C 24 8, 56 8, 77 18"
      : "M 3 16 C 24 27, 56 27, 77 14";
  const startY = direction === "up" ? 21 : 16;
  const endY = direction === "up" ? 18 : 14;
  return (
    <svg
      viewBox="0 0 80 34"
      fill="none"
      aria-hidden="true"
      className="h-8 w-full overflow-visible"
    >
      <defs>
        <linearGradient
          id={gradientId}
          gradientUnits="userSpaceOnUse"
          x1="3"
          y1="17"
          x2="77"
          y2="17"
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
      viewBox="0 0 80 76"
      fill="none"
      aria-hidden="true"
      className="h-[76px] w-full overflow-visible"
    >
      <defs>
        <linearGradient
          id={gradientId}
          gradientUnits="userSpaceOnUse"
          x1="3"
          y1="38"
          x2="78"
          y2="38"
        >
          <stop offset="0%" stopColor="hsl(var(--primary-300))" />
          <stop offset="100%" stopColor="hsl(var(--gray-400))" />
        </linearGradient>
      </defs>
      <path
        d="M 3 38 C 28 38, 44 17, 78 17"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path
        d="M 3 38 C 24 38, 44 38, 66 38"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path
        d="M 3 38 C 28 38, 44 59, 78 59"
        stroke={`url(#${gradientId})`}
        strokeWidth="1.4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <circle
        cx="3"
        cy="38"
        r="2.5"
        fill="hsl(var(--card))"
        stroke="hsl(var(--primary-300))"
        strokeWidth="1.4"
      />
      <circle cx="78" cy="17" r="2.2" fill="hsl(var(--gray-400))" />
      <circle cx="66" cy="38" r="2.2" fill="hsl(var(--gray-400))" />
      <circle cx="78" cy="59" r="2.2" fill="hsl(var(--gray-400))" />
    </svg>
  );
}

function Destination({ example }: { readonly example: Example }) {
  if (example === "apps") {
    return (
      <div className="relative h-[76px] w-[62px] @sm:w-[68px]">
        <div className={`${APP_CIRCLE_CLASS} absolute top-0 right-0`}>
          <ConnectorIcon
            icon={connectorCatalogIcon("slack")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
        <div
          className={`${APP_CIRCLE_CLASS} absolute top-1/2 left-0 z-10 -translate-y-1/2`}
        >
          <ConnectorIcon
            icon={connectorCatalogIcon("vercel")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
        <div className={`${APP_CIRCLE_CLASS} absolute right-0 bottom-0`}>
          <ConnectorIcon
            icon={connectorCatalogIcon("figma")}
            className="size-4 @sm:size-[18px]"
            loading="eager"
          />
        </div>
      </div>
    );
  }

  const Icon = { computer: Monitor, agents: Bot, files: Folder }[example];
  return (
    <div className={NODE_CIRCLE_CLASS}>
      <Icon
        className="size-5 text-foreground @sm:size-6"
        strokeWidth={1.6}
        aria-hidden="true"
      />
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
    <figure className="grid w-full max-w-[23rem] min-w-0 grid-cols-[minmax(0,1fr)_minmax(1.75rem,0.65fr)_minmax(0,1fr)_minmax(1.75rem,0.65fr)_minmax(0,1fr)] gap-x-1 gap-y-1.5 @sm:grid-cols-[minmax(0,5.25rem)_1fr_minmax(0,5.25rem)_1fr_minmax(0,5.5rem)] @sm:gap-x-1.5">
      <div
        aria-hidden="true"
        className="col-span-full grid min-h-[76px] grid-cols-subgrid items-center justify-items-center"
      >
        <div className={NODE_CIRCLE_CLASS}>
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
        <div className={NODE_CIRCLE_CLASS}>
          <OkouLogomark className="size-7 text-primary @sm:size-8" />
        </div>
        {example === "apps" ? (
          <AppsFanCurves gradientId={rightGradientId} />
        ) : (
          <FlowCurve direction="down" gradientId={rightGradientId} />
        )}
        <Destination example={example} />
      </div>
      <figcaption className="col-span-full grid grid-cols-subgrid items-start text-center text-sm leading-normal font-normal text-muted-foreground wrap-anywhere">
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
