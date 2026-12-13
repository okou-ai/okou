import { Collapsible } from "@base-ui/react/collapsible";
import { now } from "../../lib/time.ts";
import {
  ServiceDialogContent,
  serviceSummary,
} from "./remote-service-permissions.tsx";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  Dialog,
  DialogTrigger,
  Input,
  Skeleton,
  buttonVariants,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  ChevronDown,
  ChevronRight,
  LockKeyhole,
  LockKeyholeOpen,
  Monitor,
  Plus,
  Settings2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadDesktop$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { desktopEnabled$ } from "../../signals/remote-desktop.ts";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";
import {
  PermissionsAction,
  SidebarConnectors,
} from "./chat-connector-menu.tsx";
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
    <>
      <Link
        pathname="/connectors"
        options={deviceLink(device.id)}
        className="block wrap-anywhere px-2 py-1 text-sm font-medium hover:underline"
      >
        {device.displayName}
      </Link>
      {!device.connections.length && (
        <p className="px-2 py-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.noConnections;
          })}
        </p>
      )}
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
              {connection.kind !== "desktop" && (
                <span className="text-xs text-muted-foreground">
                  {connectionKindLabel(connection.kind)}
                </span>
              )}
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
      {!device.services && (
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
      )}
    </>
  );
}

function DeviceRow({
  device,
  expanded,
  time,
  threadId,
  toggle,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly expanded: boolean;
  readonly time: number;
  readonly threadId: string;
  readonly toggle: (id: string) => void;
}) {
  const { t } = useTranslation();
  const enabled = deviceAccessAllowed(device, time);
  const Icon = connectionIcons[device.connections[0]?.kind ?? "desktop"];
  const Lock = enabled ? LockKeyholeOpen : LockKeyhole;
  return (
    <Collapsible.Root
      className="@container"
      open={expanded}
      onOpenChange={() => {
        toggle(device.id);
      }}
    >
      <div className="grid grid-cols-[minmax(0,1fr)_auto_2rem] items-center">
        <Collapsible.Trigger
          render={
            <Button
              variant="quiet"
              highlightWhenOpen
              className="col-span-full row-start-1 grid h-auto min-h-12 grid-cols-subgrid gap-0 px-0 py-2 text-left font-normal text-foreground"
            />
          }
        >
          <span className="flex min-w-0 items-center gap-2 px-2">
            <span className="grid size-9 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
              <Icon aria-hidden />
            </span>
            <span className="grid min-w-0 gap-0.5">
              <span
                className="truncate text-sm font-medium"
                title={device.displayName}
              >
                {device.displayName}
              </span>
              <span className="flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground tabular-nums">
                <Lock size={14} aria-hidden />
                <span className="truncate">
                  {device.services
                    ? serviceSummary(device.services, time)
                    : enabled
                      ? t(($) => {
                          return $.authorization.computerUse.authorized;
                        })
                      : t(($) => {
                          return $.remoteDevices.off;
                        })}
                </span>
              </span>
            </span>
          </span>
          <span className="col-start-3 flex justify-center text-muted-foreground">
            {expanded ? (
              <ChevronDown aria-hidden />
            ) : (
              <ChevronRight aria-hidden />
            )}
          </span>
        </Collapsible.Trigger>
        {device.services && (
          <Dialog>
            <DialogTrigger
              render={
                <PermissionsAction
                  inline
                  label={device.displayName}
                  disabled={!device.services.length}
                />
              }
            />
            <ServiceDialogContent device={device} />
          </Dialog>
        )}
      </div>
      <Collapsible.Panel className="border-t border-border/50 p-2">
        <DeviceDetails threadId={threadId} device={device} enabled={enabled} />
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function DeviceList({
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
      {visible.length > 0 && (
        <div className="min-w-0 divide-y divide-divider rounded-xl border border-divider bg-card">
          {visible.map((device) => {
            return (
              <DeviceRow
                key={device.id}
                device={device}
                expanded={device.id === id}
                time={time}
                threadId={thread.threadId}
                toggle={toggle}
              />
            );
          })}
        </div>
      )}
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
        <DeviceList thread={thread} search={search} />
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
