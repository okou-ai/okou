import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  cn,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  surfaceVariants,
} from "@okouai/ui";
import { Blocks, Laptop, Smartphone } from "lucide-react";
import {
  developerGuide$,
  selectDeveloperClient$,
  type DeveloperClient,
} from "../../signals/onboarding/developer-guide.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { ProviderIcon } from "../okou-page/components/settings/provider-icons.tsx";

export function ClientMark({
  client,
  className,
}: {
  readonly client: DeveloperClient;
  readonly className: string;
}) {
  if (client === "cursor") {
    return (
      <svg
        aria-hidden="true"
        className={className}
        viewBox="0 0 24 24"
        fill="currentColor"
        fillRule="evenodd"
      >
        <path d="M22.106 5.68L12.5.135a.998.998 0 00-.998 0L1.893 5.68a.84.84 0 00-.419.726v11.186c0 .3.16.577.42.727l9.607 5.547a.999.999 0 00.998 0l9.608-5.547a.84.84 0 00.42-.727V6.407a.84.84 0 00-.42-.726zm-.603 1.176L12.228 22.92c-.063.108-.228.064-.228-.061V12.34a.59.59 0 00-.295-.51l-9.11-5.26c-.107-.062-.063-.228.062-.228h18.55c.264 0 .428.286.296.514z" />
      </svg>
    );
  }
  return (
    <ProviderIcon
      type={
        client === "codex" ? "codex-oauth-token" : "claude-code-oauth-token"
      }
      className={className}
    />
  );
}

export function ClientTabs({
  client,
  panelClassName,
  children,
}: {
  readonly client: DeveloperClient;
  readonly panelClassName?: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const select = useSet(selectDeveloperClient$);
  return (
    <Tabs
      className="@container min-w-0"
      value={client}
      onValueChange={(value) => {
        if (value === "codex" || value === "claude" || value === "cursor") {
          select(value);
        }
      }}
    >
      <TabsList
        className="h-auto w-full flex-wrap"
        aria-label={t(($) => {
          return $.onboarding.developer.agentTitle;
        })}
      >
        {(["codex", "claude", "cursor"] as const).map((key) => {
          return (
            <TabsTrigger
              key={key}
              value={key}
              className="h-auto min-h-8 grow px-1 @[260px]:px-2 sm:px-3"
            >
              <ClientMark
                client={key}
                className="hidden size-4 @[304px]:inline-flex"
              />
              {t(($) => {
                return $.onboarding.developer.clients[key];
              })}
            </TabsTrigger>
          );
        })}
      </TabsList>
      <TabsContent
        value={client}
        className={cn("mt-4 min-w-0 sm:mt-6", panelClassName)}
      >
        {children}
      </TabsContent>
    </Tabs>
  );
}

export function GuideScene({ src }: { readonly src: string }) {
  return (
    <img
      alt=""
      src={src}
      className="mx-auto mt-10 hidden max-h-[26dvh] w-auto max-w-full object-contain lg:block lg:h-60"
    />
  );
}

function RouteArcs() {
  return (
    <svg
      viewBox="0 0 384 40"
      fill="none"
      aria-hidden="true"
      preserveAspectRatio="none"
      className="pointer-events-none absolute inset-x-0 top-1/2 h-10 w-full -translate-y-1/2 text-muted-foreground/45"
    >
      <path
        d="M 104 23 Q 128 10, 152 18"
        stroke="currentColor"
        strokeWidth={2}
        strokeDasharray="0.5 7.5"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path
        d="M 232 18 Q 256 28, 280 20"
        stroke="currentColor"
        strokeWidth={2}
        strokeDasharray="0.5 7.5"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
    </svg>
  );
}

/** A route diagram, independent of whether the client has signed in. */
export function GuidePath({ scene }: { readonly scene: string }) {
  const { t } = useTranslation();
  const { goal, client } = useGet(developerGuide$);
  const phone = goal === "phone";
  const apps = goal === "apps";
  const origin = t(($) => {
    return phone
      ? $.onboarding.developer.phoneLabel
      : $.onboarding.developer.clients[client];
  });
  const tile = surfaceVariants({
    className:
      "relative z-10 grid size-[min(3rem,22cqw)] place-items-center sm:size-[min(4rem,22cqw)]",
  });
  return (
    <div className="@container">
      <GuideScene src={scene} />
      <div
        aria-hidden
        className="mx-auto mt-6 grid max-w-sm gap-y-2.5 text-center text-xs font-medium wrap-anywhere sm:text-sm lg:mt-9"
      >
        <div className="relative grid grid-cols-3 items-center justify-items-center">
          <RouteArcs />
          <span aria-hidden className={tile}>
            {phone ? (
              <Smartphone className="size-6 sm:size-8" />
            ) : (
              <ClientMark client={client} className="size-6 sm:size-8" />
            )}
          </span>
          <span aria-hidden className={cn(tile, "-translate-y-0.5")}>
            <OkouLogomark className="size-6 text-primary-300 sm:size-8" />
          </span>
          <span aria-hidden className={tile}>
            {apps ? (
              <Blocks className="size-6 sm:size-8" />
            ) : (
              <Laptop className="size-6 sm:size-8" />
            )}
          </span>
        </div>
        <div className="grid grid-cols-3 items-start justify-items-center gap-2">
          <span>{origin}</span>
          <span>
            {t(($) => {
              return phone
                ? $.onboarding.developer.okou
                : $.onboarding.developer.mcp;
            })}
          </span>
          <span>
            {t(($) => {
              return apps
                ? $.onboarding.developer.appsLabel
                : $.remoteDevices.usage.computer;
            })}
          </span>
        </div>
      </div>
    </div>
  );
}
