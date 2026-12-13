import { now } from "../../lib/time.ts";
import { serviceSummary } from "./remote-service-permissions.tsx";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { Button, Card, Input, Skeleton, buttonVariants, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { ChevronRight, Monitor, Plus, Settings2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadDesktop$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { desktopEnabled$ } from "../../signals/remote-desktop.ts";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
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
    <Card className="col-span-full p-3">
      <Link
        pathname="/connectors"
        options={deviceLink(device.id)}
        className="block wrap-anywhere px-2 py-1 text-sm font-medium hover:underline"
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
              className={cn(
                buttonVariants({ variant: "quiet", size: "sm" }),
                "min-w-0 flex-1 px-2 text-left font-normal text-foreground",
              )}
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
            {connection.supportsRemoteDesktop &&
              connection.kind === "desktop" &&
              (device.ownerAccess ||
                deviceAccessAllowed(device, now(), "desktop")) &&
              canView && (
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
    </Card>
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
    <Button
      variant="outline"
      highlightWhenOpen
      aria-expanded={expanded}
      className="h-auto min-w-0 flex-col items-start gap-1 whitespace-normal p-3 text-left font-normal"
      onClick={() => {
        toggle(device.id);
      }}
    >
      <Icon aria-hidden />
      <span className="w-full truncate text-sm font-medium">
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
        {device.services
          ? serviceSummary(device.services, now())
          : enabled
            ? t(($) => {
                return $.authorization.computerUse.authorized;
              })
            : t(($) => {
                return $.remoteDevices.off;
              })}
      </span>
    </Button>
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
          className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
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
              }),
            }}
            className={buttonVariants({ variant: "quiet", size: "sm" })}
          >
            {t(($) => {
              return $.remoteDevices.manage;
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
      <div className="mx-4 my-3">
        <Input
          type="search"
          value={search}
          aria-label={label}
          placeholder={label}
          onChange={(event) => {
            change(event.currentTarget.value);
          }}
        />
      </div>
      <PageScrollArea className="overscroll-contain px-4 pb-3">
        <DeviceCards thread={thread} search={search} />
        <h3 className="mt-4 border-t border-divider pt-4 text-sm font-medium">
          {t(($) => {
            return $.chat.connectors.title;
          })}
        </h3>
        <SidebarConnectors signals={signals} search={search} />
      </PageScrollArea>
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
