import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, surfaceVariants } from "@okouai/ui";
import { ArrowLeftRight, Blocks, Laptop, Smartphone } from "lucide-react";
import {
  developerGuide$,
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

export function GuideScene({ src }: { readonly src: string }) {
  return (
    <img
      alt=""
      src={src}
      className="mx-auto mt-10 hidden max-h-[26dvh] w-auto max-w-full object-contain lg:block lg:h-60"
    />
  );
}

function LinkLine() {
  return (
    <span className="w-full border-t border-dashed border-control-border" />
  );
}

/** A route diagram, independent of whether the client has signed in. */
export function GuidePath({
  scene,
  onSwitch,
}: {
  readonly scene: string;
  readonly onSwitch?: () => void;
}) {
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
      "grid size-[min(3rem,22cqw)] place-items-center sm:size-[min(4rem,22cqw)]",
  });
  return (
    <div className="@container">
      <GuideScene src={scene} />
      <div
        aria-hidden={onSwitch ? undefined : true}
        className="mx-auto mt-6 grid max-w-sm grid-cols-[minmax(0,1fr)_11%_minmax(0,1fr)_11%_minmax(0,1fr)] items-center justify-items-center gap-y-2 text-center text-xs font-medium wrap-anywhere sm:text-sm lg:mt-9"
      >
        <span aria-hidden className={tile}>
          {phone ? (
            <Smartphone className="size-6 sm:size-8" />
          ) : (
            <ClientMark client={client} className="size-6 sm:size-8" />
          )}
        </span>
        <LinkLine />
        <span aria-hidden className={tile}>
          <OkouLogomark className="size-5 overflow-visible sm:size-7 [&_path]:fill-none [&_path]:stroke-current [&_path]:stroke-[46]" />
        </span>
        <LinkLine />
        <span aria-hidden className={tile}>
          {apps ? (
            <Blocks className="size-6 sm:size-8" />
          ) : (
            <Laptop className="size-6 sm:size-8" />
          )}
        </span>
        {onSwitch ? (
          <Button
            variant="quiet"
            size="sm"
            className="-my-1.5 h-auto min-h-8 min-w-0 gap-1 px-1 text-xs whitespace-normal text-foreground sm:text-sm"
            onClick={onSwitch}
            showTooltip
            aria-label={
              t(($) => {
                return $.onboarding.developer.switchClient;
              }) +
              " · " +
              origin
            }
          >
            <span className="min-w-0 wrap-anywhere">{origin}</span>
            <ArrowLeftRight
              aria-hidden
              className="size-3.5 text-muted-foreground"
            />
          </Button>
        ) : (
          <span>{origin}</span>
        )}
        <span className="col-start-3">
          {t(($) => {
            return phone
              ? $.onboarding.developer.okou
              : $.onboarding.developer.mcp;
          })}
        </span>
        <span className="col-start-5">
          {t(($) => {
            return apps
              ? $.onboarding.developer.appsLabel
              : $.remoteDevices.usage.computer;
          })}
        </span>
      </div>
    </div>
  );
}
