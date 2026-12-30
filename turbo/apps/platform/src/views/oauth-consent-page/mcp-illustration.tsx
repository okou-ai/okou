import { Card } from "@okouai/ui";
import { Bot, Folder, Monitor, Terminal } from "lucide-react";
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
              className="size-3 sm:size-4"
            />
          );
        })}
      </div>
    );
  }
  const Icon = { computer: Monitor, agents: Bot, files: Folder }[example];
  return <Icon className="size-6 sm:size-8" />;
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
    <figure className="grid gap-2">
      <div
        aria-hidden="true"
        className="relative isolate grid grid-cols-3 justify-items-center before:absolute before:inset-x-1/6 before:top-1/2 before:-z-10 before:border-t before:border-dashed before:border-gray-400"
      >
        <Card className="relative grid size-12 place-items-center sm:size-16">
          <Terminal className="size-6 sm:size-8" />
          {logo?.startsWith("https://") && (
            <img
              key={logo}
              src={logo}
              alt=""
              referrerPolicy="no-referrer"
              className="absolute inset-0 size-full bg-[#ffffff] object-contain p-2 sm:p-3"
              onError={(event) => {
                event.currentTarget.hidden = true;
              }}
            />
          )}
        </Card>
        <Card className="grid size-12 place-items-center sm:size-16">
          <OkouLogomark className="size-7 text-primary sm:size-9" />
        </Card>
        <Card className="grid size-12 place-items-center sm:size-16">
          <Destination example={example} />
        </Card>
      </div>
      <figcaption className="grid grid-cols-3 items-start text-center text-xs font-medium wrap-anywhere sm:text-sm">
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
