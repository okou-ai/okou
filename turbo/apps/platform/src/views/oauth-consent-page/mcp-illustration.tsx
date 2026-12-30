import { ArrowRight, Bot, Folder, Monitor, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import {
  connectorCatalogIcon,
  ConnectorIcon,
} from "../okou-page/components/settings/connector-icons.tsx";

type Example = "computer" | "agents" | "files" | "apps";

function Destination({ example }: { readonly example: Example }) {
  if (example === "apps") {
    return (
      <div className="grid grid-cols-2 gap-1">
        {(["slack", "cloudflare", "figma", "vercel"] as const).map((slug) => {
          return (
            <ConnectorIcon
              key={slug}
              icon={connectorCatalogIcon(slug)}
              className="size-3 @sm:size-4"
            />
          );
        })}
      </div>
    );
  }
  const Icon = { computer: Monitor, agents: Bot, files: Folder }[example];
  return <Icon className="size-8 @sm:size-10" strokeWidth={1.6} />;
}

function ConnectionArrow() {
  return (
    <div className="flex w-5 items-center text-muted-foreground @2xs:w-8 @sm:w-12">
      <span className="grow border-t border-dashed border-gray-500" />
      <ArrowRight size={16} className="-ml-1" />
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
    <figure className="grid min-w-0 grid-cols-[minmax(0,1fr)_auto_minmax(0,1fr)_auto_minmax(0,1fr)] gap-x-1 gap-y-2">
      <div
        aria-hidden="true"
        className="col-span-full grid grid-cols-subgrid place-items-center"
      >
        <div className="relative grid size-8 place-items-center @sm:size-10">
          <Terminal className="size-full" />
          {logo?.startsWith("https://") && (
            <img
              key={logo}
              src={logo}
              alt=""
              referrerPolicy="no-referrer"
              className="absolute inset-0 size-full bg-gray-50 object-contain dark:rounded-lg dark:bg-[#ffffff] dark:p-1"
              onError={(event) => {
                event.currentTarget.hidden = true;
              }}
            />
          )}
        </div>
        <ConnectionArrow />
        <OkouLogomark className="size-9 text-primary @sm:size-11" />
        <ConnectionArrow />
        <Destination example={example} />
      </div>
      <figcaption className="col-span-full grid grid-cols-subgrid items-start text-center text-xs font-medium wrap-anywhere @sm:text-sm">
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
