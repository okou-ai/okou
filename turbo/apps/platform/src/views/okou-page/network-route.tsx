import type { IrohSessionStats } from "@okouai/core/node-tunnel/session";
import { Globe, Monitor } from "lucide-react";

import { useTranslation } from "react-i18next";

function Segment() {
  return (
    <span
      aria-hidden
      className="min-w-2 flex-1 border-t-2 border-dotted border-muted-foreground/50"
    />
  );
}

export function NetworkRoute({
  network,
}: {
  readonly network: IrohSessionStats | undefined;
}) {
  const { t } = useTranslation();
  const { homeRelay, computerRelay, pathRelay, direct, relayRegions } =
    network ?? {};
  // Keep the endpoint order and include a distinct selected relay once.
  const relays = new Map<string, string>();
  function addRelay(host: string | undefined, role: string) {
    if (host) {
      const previous = relays.get(host);
      relays.set(host, previous ? `${previous} · ${role}` : role);
    }
  }
  if (network && !direct) {
    addRelay(
      homeRelay,
      t(($) => {
        return $.remoteDesktop.browserRelay;
      }),
    );
    addRelay(
      computerRelay,
      t(($) => {
        return $.remoteDesktop.computerRelay;
      }),
    );
    addRelay(
      pathRelay,
      t(($) => {
        return $.remoteDesktop.pathRelay;
      }),
    );
  }
  const compact = relays.size > 1;
  function route() {
    if (direct) {
      return t(($) => {
        return $.remoteDevices.usage.direct;
      });
    }
    if (!network || !relays.size) {
      return "—";
    }
    const names: Readonly<Record<string, string>> = t(
      ($) => {
        return $.remoteDevices.usage.relayRegions;
      },
      { returnObjects: true },
    );
    return Array.from(relays, ([host, role], index) => {
      const region = relayRegions?.get(host);
      const label =
        region && Object.hasOwn(names, region)
          ? names[region]
          : t(($) => {
              return $.remoteDevices.usage.relay;
            });
      return (
        <span className="contents" key={host}>
          {index > 0 && <Segment />}
          <span
            title={role}
            className="min-w-0 text-center text-balance wrap-anywhere"
          >
            {label}
          </span>
        </span>
      );
    });
  }
  return (
    <div className="@container col-span-full min-w-0">
      <div className="flex items-center gap-1 text-xs @[19rem]:gap-1.5 @sm:gap-2 @sm:text-[13px]">
        {compact && (
          <Globe size={16} aria-hidden className="shrink-0 @[19rem]:hidden" />
        )}
        <span className={compact ? "@max-[19rem]:sr-only" : undefined}>
          {t(($) => {
            return $.remoteDevices.usage.browser;
          })}
        </span>
        <Segment />
        {direct ? <span>{route()}</span> : route()}
        <Segment />
        {compact && (
          <Monitor size={16} aria-hidden className="shrink-0 @[19rem]:hidden" />
        )}
        <span className={compact ? "@max-[19rem]:sr-only" : undefined}>
          {t(($) => {
            return $.remoteDevices.usage.computer;
          })}
        </span>
      </div>
    </div>
  );
}
