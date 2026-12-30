import { surfaceVariants } from "@okouai/ui";
import { Bot, ChevronRight, Folder, Monitor, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import {
  connectorCatalogIcon,
  ConnectorIcon,
} from "../okou-page/components/settings/connector-icons.tsx";

type Example = "computer" | "agents" | "files" | "apps";

const NODE_TILE_CLASS = surfaceVariants({
  radius: "compact",
  className: "flex size-12 items-center justify-center @sm:size-14",
});

function Destination({ example }: { readonly example: Example }) {
  if (example === "apps") {
    return (
      <div className="grid grid-cols-2 gap-1">
        {(["slack", "cloudflare", "figma", "vercel"] as const).map((slug) => {
          return (
            <ConnectorIcon
              key={slug}
              icon={connectorCatalogIcon(slug)}
              className="size-3.5 @sm:size-4"
            />
          );
        })}
      </div>
    );
  }
  const Icon = { computer: Monitor, agents: Bot, files: Folder }[example];
  return (
    <Icon
      className="size-5 text-foreground @sm:size-6"
      strokeWidth={1.6}
      aria-hidden="true"
    />
  );
}

function ConnectionArrow() {
  return (
    <div className="flex w-full items-center text-gray-400 dark:text-gray-500">
      <span className="flex-1 border-t border-dashed border-current" />
      <ChevronRight size={14} strokeWidth={1.75} className="-ml-1.5 shrink-0" />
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
  return (
    <figure className="grid w-full min-w-0 grid-cols-[minmax(0,1fr)_minmax(1.25rem,0.5fr)_minmax(0,1fr)_minmax(1.25rem,0.5fr)_minmax(0,1fr)] gap-x-1.5 gap-y-2.5 @sm:grid-cols-[minmax(0,5.5rem)_1fr_minmax(0,5.5rem)_1fr_minmax(0,5.5rem)] @sm:gap-x-2">
      <div
        aria-hidden="true"
        className="col-span-full grid grid-cols-subgrid items-center justify-items-center"
      >
        <div className={NODE_TILE_CLASS}>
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
        <ConnectionArrow />
        <div className={NODE_TILE_CLASS}>
          <OkouLogomark className="size-7 text-primary @sm:size-8" />
        </div>
        <ConnectionArrow />
        <div className={NODE_TILE_CLASS}>
          <Destination example={example} />
        </div>
      </div>
      <figcaption className="col-span-full grid grid-cols-subgrid items-start text-center text-xs font-medium leading-snug text-foreground wrap-anywhere @sm:text-[13px]">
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
