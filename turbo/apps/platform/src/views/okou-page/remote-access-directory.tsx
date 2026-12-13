import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  buttonVariants,
  cn,
} from "@okouai/ui";
import { BookOpen } from "lucide-react";
import { publicSiteUrl } from "../../lib/public-site-url.ts";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import {
  connectorsSearch$,
  setConnectorsSearch$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  remoteDeviceDirectory$,
  remoteDevicesEnabled$,
} from "../../signals/remote-devices.ts";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { RemoteControlPanel } from "./connectors-remote-panels.tsx";

function Count({ value }: { readonly value?: number }) {
  const numberFormat = useGet(numberFormat$);
  return value === undefined ? null : (
    <span className="text-[11px]/4 tabular-nums text-muted-foreground/70">
      {numberFormat.format(value)}
    </span>
  );
}

function DeviceCount() {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return <Count value={devices?.length} />;
}
function RemoteGuideButton() {
  const { t, i18n } = useTranslation();
  const enabled = useLastLoadable(remoteDevicesEnabled$);
  if (enabled.state !== "hasData" || !enabled.data) {
    return null;
  }
  const label = t(($) => {
    return $.remoteAccessGuide.bannerTitle;
  });
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <a
              href={publicSiteUrl(
                i18n.resolvedLanguage ?? i18n.language,
                "docs/connectors/remote-access",
              )}
              target="_blank"
              rel="noopener noreferrer"
              aria-label={label}
              className={cn(
                buttonVariants({ variant: "outline", size: "icon" }),
                "shrink-0 text-muted-foreground hover:text-foreground",
              )}
            />
          }
        >
          <BookOpen size={15} aria-hidden />
        </TooltipTrigger>
        <TooltipContent>
          <p className="text-xs">{label}</p>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function ResourceControls() {
  const { t } = useTranslation();
  const flag = useLastLoadable(remoteDevicesEnabled$);
  const devices = flag.state === "hasData" && flag.data;
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);

  return (
    <div className="flex min-w-0 flex-1 basis-72 items-center justify-end gap-2">
      <RemoteGuideButton />
      <div className="min-w-0 max-w-64 flex-1">
        <ConnectorDirectorySearch
          id="connector-directory-search"
          label={t(($) => {
            return devices
              ? $.remoteDevices.find
              : $.remoteDevices.findConnections;
          })}
          value={search}
          onChange={setSearch}
        />
      </div>
    </div>
  );
}

export function RemoteAccessDirectory() {
  const session = useGet(authenticatedSessionKey$);
  const { t } = useTranslation();
  const enabled = useLastLoadable(remoteDevicesEnabled$);
  return session ? (
    <div key={session} className="@container grid min-w-0 gap-4">
      <div className="flex min-w-0 flex-wrap items-center gap-3">
        <h2
          id="remote-resource-heading"
          className="flex items-center gap-2 text-sm font-medium"
        >
          {t(($) => {
            return $.remoteAccessDirectory.devices;
          })}
          {enabled.state === "hasData" && enabled.data && <DeviceCount />}
        </h2>
        <ResourceControls />
      </div>
      <RemoteControlPanel />
    </div>
  ) : null;
}
