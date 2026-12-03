import { remoteDraftBoundary$ } from "../../signals/remote-form-draft.ts";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { Laptop, Network, KeyRound } from "lucide-react";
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
import { RemoteCredentialsPanel } from "./remote-credentials-page.tsx";

function Count({ value }: { readonly value?: number }) {
  const numberFormat = useGet(numberFormat$);
  return value === undefined ? null : (
    <span className="ml-auto text-xs font-normal tabular-nums text-muted-foreground">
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
      description: t(($) => {
        return legacy
          ? $.remoteControlSetup.entryDescription
          : $.remoteAccessDirectory.devicesDescription;
      }),
      icon: Laptop,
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
      description: t(($) => {
        return $.remoteAccessDirectory.networksDescription;
      }),
      icon: Network,
      count: <NetworkCount />,
    },
    {
      value: "credentials" as const,
      label: t(($) => {
        return $.connectors.catalog.remoteControl.credentials;
      }),
      description: t(($) => {
        return $.remoteControlSetup.credentialsDescription;
      }),
      icon: KeyRound,
      count: <CredentialCount />,
    },
  ];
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
      className="flex flex-wrap items-center gap-2"
    >
      <div className="min-w-0 flex-1">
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
        <Skeleton className="h-8 w-28" />
      ) : (
        <div className="ml-auto">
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

function OwnerDirectory({
  scope,
  covered,
}: {
  readonly scope: RemoteAccessScope;
  readonly covered: boolean;
}) {
  const { t } = useTranslation();
  const items = useResourceLabels();
  const mountDraft = useSet(useGet(remoteDraftBoundary$));
  const current = items.find((item) => {
    return item.value === scope;
  });
  const params = useGet(searchParams$);
  const setScope = useSet(setConnectorsScope$);
  const label = t(($) => {
    return $.connectors.catalog.remoteAccess;
  });
  return (
    <div className="@container" ref={mountDraft}>
      <div className="grid min-w-0 gap-3 @2xl:grid-cols-[11.5rem_minmax(0,1fr)] @2xl:items-start @2xl:gap-6">
        <nav
          aria-label={label}
          className="sticky top-0 hidden min-w-0 grid-cols-[minmax(0,1fr)] gap-1 border-r border-divider pr-3 @2xl:grid"
        >
          {items.map(({ value, label: name, icon: Icon, count }) => {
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
                className={buttonVariants({
                  variant: "quiet",
                  size: "sm",
                  className:
                    "h-auto min-h-9 w-full min-w-0 justify-start gap-2 whitespace-normal text-left text-muted-foreground aria-[current=page]:bg-gray-50 aria-[current=page]:font-semibold aria-[current=page]:text-foreground",
                })}
              >
                <Icon size={16} aria-hidden />
                <span className="min-w-0 break-words">{name}</span>
                {count}
              </Link>
            );
          })}
        </nav>
        <div className="@2xl:hidden">
          <Select
            items={items}
            value={scope}
            onValueChange={(value) => {
              if (value) {
                setScope(value);
              }
            }}
          >
            <SelectTrigger aria-label={label} className="w-auto max-w-full">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              {items.map((item) => {
                return (
                  <SelectItem key={item.value} value={item.value}>
                    {item.label}
                  </SelectItem>
                );
              })}
            </SelectContent>
          </Select>
        </div>
        <div className="grid min-w-0 gap-4">
          <header className="grid gap-1">
            <h2
              id="remote-resource-heading"
              className="sr-only text-lg font-semibold tracking-tight @2xl:not-sr-only"
            >
              {current?.label}
            </h2>
            <p className="text-sm text-muted-foreground">
              {current?.description}
            </p>
          </header>
          <div className="@container grid min-w-0 gap-4">
            {scope === "credentials" ? (
              <RemoteCredentialsPanel />
            ) : (
              <>
                <ResourceControls network={scope === "private-network"} />
                {scope === "private-network" ? (
                  <PrivateNetworkPanel covered={covered} />
                ) : (
                  <RemoteControlPanel covered={covered} />
                )}
              </>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
