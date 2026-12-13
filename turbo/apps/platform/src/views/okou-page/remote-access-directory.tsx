import { remoteDraftBoundary$ } from "../../signals/remote-form-draft.ts";
import {
  Skeleton,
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
  connectorsScopeSearchParams,
  setConnectorsScope$,
  type RemoteAccessScope,
} from "../../signals/okou-page/settings/connector-directory-route.ts";
import {
  connectorsSearch$,
  setConnectorsSearch$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  enterRemoteSetup$,
  setRemoteNetworkPicker$,
} from "../../signals/remote-control-setup.ts";
import {
  remoteDeviceDirectory$,
  mountRemoteDeviceCreation$,
  setRemoteDeviceCreationOpen$,
  remoteDevicesEnabled$,
} from "../../signals/remote-devices.ts";
import { privateNetworkDirectorySummary$ } from "../../signals/remote-resource-detail.ts";
import { searchParams$ } from "../../signals/route.ts";
import { sshCredentials$, sshSummary$ } from "../../signals/ssh.ts";
import { vncCredentials$, vncSummary$ } from "../../signals/vnc.ts";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { Link } from "../router/link.tsx";
import {
  ConnectorDirectorySearch,
  DirectoryAddButton,
} from "./connector-directory-controls.tsx";
import {
  PrivateNetworkPanel,
  RemoteControlPanel,
} from "./connectors-remote-panels.tsx";
import {
  RemoteCredentialsPanel,
  RemoteCredentialsToolbar,
} from "./remote-credentials-page.tsx";

function Count({ value }: { readonly value?: number }) {
  const numberFormat = useGet(numberFormat$);
  return value === undefined ? null : (
    <span className="text-[11px]/4 tabular-nums text-muted-foreground/70">
      {numberFormat.format(value)}
    </span>
  );
}

function LegacyConnectionCount() {
  const ssh = useLastResolved(sshSummary$);
  const vnc = useLastResolved(vncSummary$);
  return (
    <Count
      value={
        ssh !== undefined && vnc !== undefined
          ? (ssh?.configuredCount ?? 0) + (vnc?.configuredCount ?? 0)
          : undefined
      }
    />
  );
}
function DeviceCount() {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return <Count value={devices?.length} />;
}
function NetworkCount() {
  return (
    <Count
      value={useLastResolved(privateNetworkDirectorySummary$)?.configuredCount}
    />
  );
}
function CredentialCount() {
  const ssh = useLastResolved(sshCredentials$);
  const vnc = useLastResolved(vncCredentials$);
  return (
    <Count
      value={
        ssh !== undefined && vnc !== undefined
          ? (ssh?.length ?? 0) + (vnc?.length ?? 0)
          : undefined
      }
    />
  );
}

function useResourceLabels() {
  const { t } = useTranslation();
  const flag = useLastLoadable(remoteDevicesEnabled$);
  const legacy =
    flag.state !== "loading" && !(flag.state === "hasData" && flag.data);
  return [
    {
      value: "remote-control" as const,
      label: t(($) => {
        return legacy
          ? $.remoteDevices.connections
          : $.remoteAccessDirectory.devices;
      }),
      count:
        flag.state === "loading" ? null : legacy ? (
          <LegacyConnectionCount />
        ) : (
          <DeviceCount />
        ),
    },
    {
      value: "private-network" as const,
      label: t(($) => {
        return $.remoteControlSetup.networkTitle;
      }),
      count: <NetworkCount />,
    },
    {
      value: "credentials" as const,
      label: t(($) => {
        return $.connectors.catalog.remoteControl.credentials;
      }),
      count: <CredentialCount />,
    },
  ];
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

function ResourceControls({ network }: { readonly network: boolean }) {
  const { t } = useTranslation();
  const flag = useLastLoadable(remoteDevicesEnabled$);
  const devices = flag.state === "hasData" && flag.data;
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);
  const addDevice = useSet(setRemoteDeviceCreationOpen$);
  const mountCreation = useSet(mountRemoteDeviceCreation$);
  const addConnection = useSet(enterRemoteSetup$);
  const addNetwork = useSet(setRemoteNetworkPicker$);
  return (
    <div
      ref={devices && !network ? mountCreation : undefined}
      className="flex min-w-0 flex-1 basis-72 items-center justify-end gap-2"
    >
      <RemoteGuideButton />
      <div className="min-w-0 max-w-64 flex-1">
        <ConnectorDirectorySearch
          id="connector-directory-search"
          label={t(($) => {
            return network
              ? $.remoteNetworkScope.find
              : devices
                ? $.remoteDevices.find
                : $.remoteDevices.findConnections;
          })}
          value={search}
          onChange={setSearch}
        />
      </div>
      {!network && flag.state === "loading" ? (
        <Skeleton className="h-9 w-28 shrink-0" />
      ) : (
        <div className="shrink-0">
          <DirectoryAddButton
            primary
            id="remote-directory-add"
            label={t(($) => {
              return network
                ? $.remoteControlSetup.addNetwork
                : devices
                  ? $.remoteDevices.add
                  : $.remoteControlSetup.add;
            })}
            onClick={() => {
              if (network) {
                addNetwork(true);
              } else if (devices) {
                addDevice(true);
              } else {
                addConnection();
              }
            }}
          />
        </div>
      )}
    </div>
  );
}

export function RemoteAccessDirectory({
  scope,
  covered,
}: {
  readonly scope: RemoteAccessScope;
  readonly covered: boolean;
}) {
  const session = useGet(authenticatedSessionKey$);
  return session ? (
    <OwnerDirectory key={session} scope={scope} covered={covered} />
  ) : null;
}

/**
 * Devices, private networks and saved logins use toolbar-height links because
 * each scope has its own address. The selected fill matches the Artifacts
 * catalog's kind filter.
 */
function RemoteAccessTabs({ scope }: { readonly scope: RemoteAccessScope }) {
  const { t } = useTranslation();
  const items = useResourceLabels();
  const params = useGet(searchParams$);
  const setScope = useSet(setConnectorsScope$);
  return (
    <nav
      aria-label={t(($) => {
        return $.connectors.catalog.remoteAccess;
      })}
      className="flex min-w-0 flex-wrap items-center gap-0.5"
    >
      {items.map(({ value, label, count }) => {
        return (
          <Link
            key={value}
            pathname="/connectors"
            options={{
              searchParams: connectorsScopeSearchParams(params, value),
            }}
            onClick={(event) => {
              if (shouldHandleLinkClick(event)) {
                // Keep the current directory mounted while switching resources.
                event.preventDefault();
                if (scope !== value) {
                  setScope(value);
                }
              }
            }}
            aria-current={scope === value ? "page" : undefined}
            data-testid={`connectors-scope-${value}`}
            className="inline-flex h-9 shrink-0 items-center justify-center gap-1.5 whitespace-nowrap rounded-md px-3 text-sm font-medium text-muted-foreground outline-none transition-colors not-aria-[current=page]:hover:bg-state-hover not-aria-[current=page]:hover:text-foreground aria-[current=page]:bg-muted aria-[current=page]:text-foreground focus-visible:ring-2 focus-visible:ring-ring"
          >
            {label}
            {count}
          </Link>
        );
      })}
    </nav>
  );
}

function OwnerDirectory({
  scope,
  covered,
}: {
  readonly scope: RemoteAccessScope;
  readonly covered: boolean;
}) {
  const items = useResourceLabels();
  const mountDraft = useSet(useGet(remoteDraftBoundary$));
  const current = items.find((item) => {
    return item.value === scope;
  });
  return (
    <div className="@container grid min-w-0 gap-4" ref={mountDraft}>
      <h2 id="remote-resource-heading" className="sr-only">
        {current?.label}
      </h2>
      <div className="flex min-w-0 flex-wrap items-center gap-3">
        <RemoteAccessTabs scope={scope} />
        {scope === "credentials" ? (
          <RemoteCredentialsToolbar leading={<RemoteGuideButton />} />
        ) : (
          <ResourceControls network={scope === "private-network"} />
        )}
      </div>
      {scope === "credentials" ? (
        <RemoteCredentialsPanel />
      ) : scope === "private-network" ? (
        <PrivateNetworkPanel covered={covered} />
      ) : (
        <RemoteControlPanel covered={covered} />
      )}
    </div>
  );
}
