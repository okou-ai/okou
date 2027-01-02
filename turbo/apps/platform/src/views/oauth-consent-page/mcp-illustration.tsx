import { cn } from "@okouai/ui";
import { Bot, Folder, Monitor, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { McpExampleId } from "../../signals/onboarding/mcp-consent.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import {
  connectorCatalogIcon,
  ConnectorIcon,
} from "../okou-page/components/settings/connector-icons.tsx";

const NODE_CIRCLE_CLASS =
  "flex size-11 items-center justify-center rounded-full border border-border/70 bg-card shadow-xs";

const APP_CIRCLE_CLASS =
  "flex size-9 items-center justify-center rounded-full border border-border/70 bg-card shadow-xs";

function Destination({ example }: { readonly example: McpExampleId }) {
  if (example === "apps") {
    return (
      <div className="flex h-11 items-center justify-center">
        <div className={cn(APP_CIRCLE_CLASS, "relative z-30")}>
          <ConnectorIcon
            icon={connectorCatalogIcon("vercel")}
            className="size-4"
            loading="eager"
          />
        </div>
        <div className={cn(APP_CIRCLE_CLASS, "relative z-20 -ml-2")}>
          <ConnectorIcon
            icon={connectorCatalogIcon("slack")}
            className="size-4"
            loading="eager"
          />
        </div>
        <div className={cn(APP_CIRCLE_CLASS, "relative z-10 -ml-2")}>
          <ConnectorIcon
            icon={connectorCatalogIcon("figma")}
            className="size-4"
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
        className="size-5 text-foreground"
        strokeWidth={1.5}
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
  readonly example: McpExampleId;
  readonly target: string;
}) {
  const { t } = useTranslation();

  return (
    <figure className="relative flex min-w-0 flex-col gap-2.5 rounded-xl bg-muted px-2 py-7 dark:bg-nested-fill @sm:px-6 @sm:py-9">
      <div className="relative grid grid-cols-3 items-center justify-items-center">
        <svg
          viewBox="0 0 540 44"
          fill="none"
          aria-hidden="true"
          preserveAspectRatio="none"
          className="pointer-events-none absolute inset-0 h-11 w-full text-muted-foreground/45"
        >
          <path
            d="M 126 25 Q 180 11, 234 25"
            stroke="currentColor"
            strokeWidth={2}
            strokeDasharray="0.5 7.5"
            strokeLinecap="round"
            vectorEffect="non-scaling-stroke"
          />
          <path
            d="M 306 25 Q 360 11, 414 25"
            stroke="currentColor"
            strokeWidth={2}
            strokeDasharray="0.5 7.5"
            strokeLinecap="round"
            vectorEffect="non-scaling-stroke"
          />
        </svg>

        <div className={cn(NODE_CIRCLE_CLASS, "relative z-10")}>
          <div className="relative grid size-5 place-items-center">
            <Terminal
              className="size-5 text-foreground"
              strokeWidth={1.5}
              aria-hidden="true"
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

        <div className={cn(NODE_CIRCLE_CLASS, "relative z-10")}>
          <OkouLogomark className="size-5 text-primary" />
        </div>

        <div className="relative z-10">
          <Destination example={example} />
        </div>
      </div>

      <figcaption className="grid grid-cols-3 items-start gap-2 text-center text-sm leading-5 font-medium text-foreground wrap-anywhere">
        <bdi className="line-clamp-2" title={client}>
          {client}
        </bdi>
        <span>
          {t(($) => {
            return $.auth.mcp.service;
          })}
        </span>
        <span>{target}</span>
      </figcaption>
    </figure>
  );
}
