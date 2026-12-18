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
  inline = false,
}: {
  readonly host: string;
  readonly role: string;
  readonly inline?: boolean;
}) {
  const { t } = useTranslation();
  const code = regions.find((region) => {
    return host === `${region}.relay.okou.site`;
  });
  return (
    <span
      title={`${role} · ${host}`}
      className="min-w-0 text-center wrap-anywhere"
    >
      {code ? (
        <>
          <span>
            {t(($) => {
              return $.remoteDevices.usage.relayRegions[code];
            })}
          </span>
          <span
            className={
              inline
                ? "ml-1 font-mono"
                : "block font-mono text-xs text-muted-foreground"
            }
          >
            {code}
          </span>
        </>
      ) : (
        host
      )}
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
  const browser = t(($) => {
    return $.remoteDesktop.browserRelay;
  });
  const computer = t(($) => {
    return $.remoteDesktop.computerRelay;
  });
  const path = t(($) => {
    return $.remoteDesktop.pathRelay;
  });
  // A selected QUIC path can outlive a change of home relay. Keep it
  // separate from the endpoints instead of inventing another hop.
  const hasHome = homeRelay || computerRelay;
  const twoRelays =
    !direct && homeRelay && computerRelay && homeRelay !== computerRelay;
  const separatePath =
    !direct &&
    hasHome &&
    pathRelay &&
    pathRelay !== homeRelay &&
    pathRelay !== computerRelay;
  function relays() {
    if (!network) {
      return children ?? "—";
    }
    if (direct) {
      return t(($) => {
        return $.remoteDevices.usage.direct;
      });
    }
    if (!hasHome) {
      return pathRelay ? <RelayName host={pathRelay} role={path} /> : "—";
    }
    if (homeRelay && homeRelay === computerRelay) {
      return <RelayName host={homeRelay} role={`${browser} · ${computer}`} />;
    }
    return (
      <>
        {homeRelay && <RelayName host={homeRelay} role={browser} />}
        {homeRelay && computerRelay && <Segment />}
        {computerRelay && <RelayName host={computerRelay} role={computer} />}
      </>
    );
  }
  return (
    <div className="@container col-span-full grid min-w-0 gap-1">
      <div className="flex items-center gap-1 text-xs @[19rem]:gap-1.5 @sm:gap-2 @sm:text-[13px]">
        {twoRelays && (
          <Globe size={16} aria-hidden className="shrink-0 @[19rem]:hidden" />
        )}
        <span className={twoRelays ? "@max-[19rem]:sr-only" : undefined}>
          {t(($) => {
            return $.remoteDevices.usage.browser;
          })}
        </span>
        <Segment />
        {relays()}
        <Segment />
        {twoRelays && (
          <Monitor size={16} aria-hidden className="shrink-0 @[19rem]:hidden" />
        )}
        <span className={twoRelays ? "@max-[19rem]:sr-only" : undefined}>
          {t(($) => {
            return $.remoteDevices.usage.computer;
          })}
        </span>
      </div>
      {separatePath && (
        <div className="text-center text-xs text-muted-foreground">
          {path} · <RelayName host={pathRelay} role={path} inline />
        </div>
      )}
    </div>
  );
}
