import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { Button, Input, Skeleton, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { ChevronRight, Monitor, Plus, Search, Settings2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadDesktop$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { desktopEnabled$ } from "../../signals/remote-desktop.ts";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { Link } from "../router/link.tsx";
import { SidebarConnectors } from "./chat-connector-menu.tsx";
import { useComposerDevices } from "./composer-remote-devices.tsx";
import {
  connectionIcons,
  connectionKindLabel,
  deviceLink,
  directoryParams,
  matchesRemoteDevice,
  RemoteDeviceLoadError,
  RemoteDevicePolicyControl,
} from "./remote-device-directory.tsx";

function DeviceDetails({
  device,
  enabled,
  threadId,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly enabled: boolean;
  readonly threadId: string;
}) {
  const { t } = useTranslation();
  const openDesktop = useSet(openThreadDesktop$);
  const canView = useLastResolved(desktopEnabled$);
  return (
    <div className="col-span-full rounded-surface border border-divider p-3">
      <Link
        pathname="/connectors"
        options={deviceLink(device.id)}
        className="block break-words px-2 py-1 text-sm font-medium hover:underline"
      >
        {device.displayName}
      </Link>
      {device.connections.map((connection) => {
        const Icon = connectionIcons[connection.kind];
        return (
          <div key={connection.id} className="flex items-center gap-1">
            <Link
              pathname="/connectors"
              options={{
                searchParams: remoteResourceSearchParams(
                  deviceLink(device.id).searchParams,
                  connection.kind,
                  connection.id,
                ),
              }}
              className="flex min-w-0 flex-1 items-center gap-2 rounded-lg p-2 text-sm hover:bg-state-hover"
            >
              <Icon size={16} className="shrink-0" aria-hidden />
              <span className="min-w-0 flex-1 truncate">
                {connection.displayName}
              </span>
              <span className="text-xs text-muted-foreground">
                {connectionKindLabel(connection.kind)}
              </span>
              <ChevronRight size={14} aria-hidden />
            </Link>
            {connection.kind === "desktop" && enabled && canView && (
              <Button
                size="sm"
                variant="quiet"
                onClick={() => {
                  openDesktop(threadId, connection.id, device.displayName);
                }}
              >
                {t(($) => {
                  return $.remoteDesktop.view;
                })}
              </Button>
            )}
          </div>
        );
      })}
      <div className="mt-1 border-t border-divider pt-2">
        <RemoteDevicePolicyControl
          device={device}
          enabled={enabled}
          fullWidth
        />
        <p className="mt-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.accessImmediateHelp;
          })}
        </p>
      </div>
    </div>
  );
}

function DeviceCard({
  device,
  expanded,
  enabled,
  toggle,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly expanded: boolean;
  readonly enabled: boolean;
  readonly toggle: (id: string) => void;
}) {
  const { t } = useTranslation();
  const kinds = [
    ...new Set(
      device.connections.map((connection) => {
        return connection.kind;
      }),
    ),
  ];
  const Icon = connectionIcons[kinds[0] ?? "desktop"];

  return (
    <button
      type="button"
      aria-expanded={expanded}
      className={cn(
        "flex min-w-0 flex-col items-start gap-1 rounded-surface border border-divider p-3 text-left hover:bg-state-hover",
        expanded && "border-primary bg-gray-50",
      )}
      onClick={() => {
        toggle(device.id);
      }}
    >
      <Icon size={18} aria-hidden />
      <span
        className="w-full truncate text-sm font-medium"
        title={device.displayName}
      >
        {device.displayName}
      </span>
      <span className="text-xs text-muted-foreground">
        {kinds.length
          ? kinds.map(connectionKindLabel).join(" · ")
          : t(($) => {
              return $.remoteDevices.noConnections;
            })}
      </span>
      <span className="text-xs">
        {enabled
          ? t(($) => {
              return $.authorization.computerUse.authorized;
            })
          : t(($) => {
              return $.remoteDevices.off;
            })}
      </span>
    </button>
  );
}

function DeviceCards({
  thread,
  search,
}: {
  readonly thread: ChatPanelSignals;
  readonly search: string;
}) {
  const { t } = useTranslation();
  const { mount, devices, load, expiry, time, allowed } = useComposerDevices();
  const panel = thread.composer.connector.chatAccess.panel;
  const id = useGet(panel.deviceId$);
  const toggle = useSet(panel.toggleDevice$);
  const all = useGet(panel.showAll$);
  const expand = useSet(panel.expandDevices$);
  const term = search.trim().toLocaleLowerCase();
  const matches =
    devices?.filter((device) => {
      return matchesRemoteDevice(device, term);
    }) ?? [];
  const visible = term || all ? matches : matches.slice(0, 2);
  const cards = visible.map((device) => {
    return (
      <DeviceCard
        key={device.id}
        device={device}
        expanded={device.id === id}
        enabled={deviceAccessAllowed(device, time)}
        toggle={toggle}
      />
    );
  });
  const index = visible.findIndex((device) => {
    return device.id === id;
  });
  const selected = visible[index];
  if (selected) {
    // Place details immediately after the selected pair of device cards.
    const afterRow = (Math.floor(index / 2) + 1) * 2;
    cards.splice(
      afterRow,
      0,
      <DeviceDetails
        key={`details:${selected.id}`}
        threadId={thread.threadId}
        device={selected}
        enabled={deviceAccessAllowed(selected, time)}
      />,
    );
  }
  return (
    <section ref={mount}>
      {expiry}
      <div className="flex items-center gap-2">
        <h3 className="min-w-0 flex-1 text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.title;
          })}
        </h3>
        {allowed && (
          <span className="text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.remoteDevices.authorizedCount;
              },
              { value: allowed.length },
            )}
          </span>
        )}
        <Link
          pathname="/connectors"
          options={deviceLink()}
          aria-label={t(($) => {
            return $.remoteDevices.manage;
          })}
          className="rounded-lg p-2 text-muted-foreground hover:bg-state-hover"
        >
          <Settings2 size={16} />
        </Link>
      </div>
      {load.state === "hasError" && <RemoteDeviceLoadError />}
      {load.state === "loading" && !devices && (
        <Skeleton className="h-20 w-full" />
      )}
      {load.state === "hasData" &&
        !matches.length &&
        (term ? (
          <p className="p-2 text-sm text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.noMatches;
            })}
          </p>
        ) : (
          <Link
            pathname="/connectors"
            options={{
              searchParams: new URLSearchParams({
                ...directoryParams,
                setup: "add",
              }),
            }}
            className="block rounded-lg p-2 text-sm text-muted-foreground hover:bg-state-hover"
          >
            {t(($) => {
              return $.remoteDevices.add;
            })}
          </Link>
        ))}
      <div className="grid grid-cols-2 gap-2">{cards}</div>
      {visible.length < matches.length && (
        <Button variant="quiet" size="sm" onClick={expand}>
          {t(($) => {
            return $.chat.resources.showMore;
          })}
        </Button>
      )}
    </section>
  );
}

export function ConnectionsPanel({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const signals = thread.composer;
  const panel = signals.connector.chatAccess.panel;
  const mount = useSet(panel.mount$);
  const search = useGet(panel.search$);
  const change = useSet(panel.searchConnections$);
  const add = useSet(signals.connector.openAddConnectorsDialog$);
  const connect = useSet(signals.computer.setComputerUseDownloadDialogOpen$);
  const trigger = useSet(signals.connector.setTriggerRef$);
  const label = t(($) => {
    return $.chat.connectors.findConnections;
  });
  return (
    <div ref={mount} className="flex min-h-0 flex-1 flex-col">
      <div className="relative mx-4 my-3">
        <Search
          size={16}
          aria-hidden
          className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
        />
        <Input
          type="search"
          value={search}
          aria-label={label}
          placeholder={label}
          className="pl-8"
          onChange={(event) => {
            change(event.currentTarget.value);
          }}
        />
      </div>
      <div className="min-h-0 flex-1 overflow-y-auto px-4 pb-3">
        <DeviceCards thread={thread} search={search} />
        <h3 className="mt-4 border-t border-divider pt-4 text-sm font-medium">
          {t(($) => {
            return $.chat.connectors.title;
          })}
        </h3>
        <SidebarConnectors signals={signals} search={search} />
      </div>
      <footer className="flex shrink-0 flex-wrap gap-1 border-t border-divider p-2">
        <Button ref={trigger} variant="quiet" size="sm" onClick={add}>
          <Plus size={16} />
          {t(($) => {
            return $.chat.connectors.addConnectors;
          })}
        </Button>
        <Button
          variant="quiet"
          size="sm"
          onClick={() => {
            connect(true);
          }}
        >
          <Monitor size={16} />
          {t(($) => {
            return $.chat.computerUse.connectMyComputer;
          })}
        </Button>
      </footer>
    </div>
  );
}
