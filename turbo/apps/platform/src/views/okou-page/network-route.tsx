import type { IrohSessionStats } from "@okouai/core/node-tunnel/session";
import { Globe, Monitor } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

const regions = [
  "wnam",
  "enam",
  "weur",
  "eeur",
  "apac",
  "sam",
  "us-cn2",
  "ap-cn2",
] as const;

function RelayName({
  host,
  role,
}: {
  readonly host: string;
  readonly role: string;
}) {
  const { t } = useTranslation();
  const code = regions.find((region) => {
    return host === `${region}.relay.okou.site`;
  });
  return (
    <span
      title={role}
      className="min-w-0 text-center text-balance wrap-anywhere"
    >
      {code
        ? t(($) => {
            return $.remoteDevices.usage.relayRegions[code];
          })
        : host}
    </span>
  );
}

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
  children,
}: {
  readonly network: IrohSessionStats | undefined;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const { homeRelay, computerRelay, pathRelay, direct } = network ?? {};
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
      return network ? "—" : (children ?? "—");
    }
    return Array.from(relays, ([host, role], index) => {
      return (
        <span className="contents" key={host}>
          {index > 0 && <Segment />}
          <RelayName host={host} role={role} />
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
        {route()}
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
