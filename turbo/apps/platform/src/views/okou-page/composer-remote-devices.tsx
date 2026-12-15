import { computersEnabled$ } from "../../signals/computers.ts";
import { NodeActions } from "./remote-node-actions.tsx";
import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import {
  ServicePermissionButton,
  serviceSummary,
} from "./remote-service-permissions.tsx";
import { openThreadRemote$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { desktopHref } from "../../signals/remote-desktop.ts";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  cn,
  Input,
  PopoverClose,
  PopoverItem,
  Skeleton,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import {
  ArrowLeft,
  ChevronRight,
  Monitor,
  Search,
  Settings2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  deviceAccessAllowed,
  focusDeviceMenuControl$,
  mountRemoteHostStatus$,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { Link } from "../router/link.tsx";
import { ChatConnectorMenu } from "./chat-connector-menu.tsx";
import {
  DeviceIdentity,
  OfflineNode,
  useDeviceHost,
  connectionKindLabel,
  connectionIcons,
  deviceLink,
  directoryParams,
  RemoteDeviceLoadError,
  RemoteDevicePolicyControl,
  matchesRemoteDevice,
  useDeviceExpiry,
} from "./remote-device-directory.tsx";

export function NodeShortcut({
  device,
  threadId,
  time,
  popover = false,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly threadId?: string;
  readonly time: number;
  readonly popover?: boolean;
}) {
  const open = useSet(openThreadRemote$);
  const paired = device.connections.find((c) => {
    return c.kind === "desktop";
  });
  const host = useDeviceHost(paired);
  if (!paired) {
    return null;
  }
  const identity = (
    <DeviceIdentity
      listRow
      device={device}
      paired={paired}
      className="min-w-0 flex-1 py-2"
    />
  );
  const offline = host?.status === "offline";
  const dashboard = (
    <button
      type="button"
      className="flex flex-1 min-w-0 items-center text-left rounded-md hover:bg-state-hover"
      onClick={() => {
        open(threadId, {
          connectionId: paired.id,
          name: device.displayName,
          type: "dashboard",
        });
      }}
    >
      {identity}
    </button>
  );
  return (
    <div className="flex min-w-0 items-center gap-1 px-2">
      {offline ? (
        <OfflineNode name={device.displayName} lastSeen={host.lastSeenAt}>
          {identity}
        </OfflineNode>
      ) : (
        <>
          {popover ? <PopoverClose render={dashboard} /> : dashboard}
          <NodeActions device={device} connection={paired} time={time}>
            {(tab, Icon, label) => {
              const button = (
                <Button
                  variant="quiet"
                  size="icon-xs"
                  aria-label={label}
                  showTooltip
                  onClick={() => {
                    open(threadId, {
                      connectionId: paired.id,
                      name: device.displayName,
                      type: tab,
                    });
                  }}
                >
                  <Icon size={16} aria-hidden />
                </Button>
              );
              return popover ? <PopoverClose render={button} /> : button;
            }}
          </NodeActions>
        </>
      )}
      {device.services ? (
        <ServicePermissionButton
          device={device}
          summary={serviceSummary(device.services, time, device.unifiedAccess)}
        />
      ) : (
        <RemoteDevicePolicyControl
          device={device}
          enabled={deviceAccessAllowed(device, time)}
        />
      )}
    </div>
  );
}
function ComposerDeviceRow({
  threadId,
  device,
  time,
}: {
  readonly threadId?: string;
  readonly device: RemoteDeviceDirectoryItem;
  readonly time: number;
}) {
  const { t } = useTranslation();
  const open = useSet(openThreadRemote$);
  const desktop = device.connections.find((c) => {
    return c.kind === "desktop";
  });
  const Icon = connectionIcons[device.connections[0]?.kind ?? "desktop"];
  const ios = device.connections.find((c) => {
    return c.kind === "ios";
  });
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  if (sidebar && desktop) {
    return (
      <li>
        <NodeShortcut device={device} threadId={threadId} time={time} popover />
      </li>
    );
  }
  return (
    <li className="grid min-h-12 grid-cols-[1.125rem_minmax(0,1fr)_fit-content(55%)] items-center gap-2 rounded-md px-2 py-1 hover:bg-state-hover">
      <Icon size={16} aria-hidden className="text-muted-foreground" />
      <div className="grid min-w-0">
        <PopoverClose
          nativeButton={false}
          role="link"
          render={
            <Link
              pathname="/connectors"
              options={deviceLink(device.id)}
              title={device.displayName}
              className="truncate text-sm hover:underline"
            />
          }
        >
          {device.displayName}
        </PopoverClose>
        {(!desktop || ios) && (
          <span className="truncate text-xs text-muted-foreground">
            {ios
              ? connectionKindLabel(ios.kind)
              : t(($) => {
                  return $.remoteDevices.noConnections;
                })}
          </span>
        )}
      </div>
      {desktop &&
        desktop.supportsRemoteDesktop !== false &&
        (device.ownerAccess ||
          deviceAccessAllowed(device, time, "desktop")) && (
          <PopoverClose
            className="col-start-2 row-start-2 justify-self-start text-xs font-medium text-primary hover:underline"
            nativeButton={Boolean(threadId)}
            render={
              threadId ? (
                <button
                  type="button"
                  onClick={() => {
                    open(threadId, {
                      connectionId: desktop.id,
                      name: device.displayName,
                      type: "desktop",
                    });
                  }}
                />
              ) : (
                <a
                  href={desktopHref(desktop.id)}
                  target="_blank"
                  rel="noopener noreferrer"
                />
              )
            }
          >
            {t(($) => {
              return $.remoteDesktop.title;
            })}
          </PopoverClose>
        )}
      <RemoteDevicePolicyControl
        device={device}
        enabled={deviceAccessAllowed(device, time)}
      />
    </li>
  );
}

function ComposerDeviceList({
  threadId,
  devices,
  failed,
  time,
  search,
  onSearchChange,
}: {
  readonly threadId?: string;
  readonly devices: readonly RemoteDeviceDirectoryItem[] | undefined;
  readonly failed: boolean;
  readonly time: number;
  readonly search: string;
  readonly onSearchChange: (search: string) => void;
}) {
  const { t } = useTranslation();
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  const monitor = useSet(mountRemoteHostStatus$);
  const term = search.trim().toLocaleLowerCase();
  const visible = devices?.filter(({ displayName, connections }) => {
    return matchesRemoteDevice({ displayName, connections }, term);
  });
  return (
    <>
      <div className="shrink-0 px-2.5 pb-2">
        <div className="relative">
          <Search
            size={16}
            aria-hidden
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
          />
          <Input
            type="search"
            className="pl-8"
            aria-label={t(($) => {
              return $.remoteDevices.find;
            })}
            placeholder={t(($) => {
              return $.remoteDevices.find;
            })}
            value={search}
            onChange={(event) => {
              return onSearchChange(event.currentTarget.value);
            }}
          />
        </div>
      </div>
      <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain border-t border-divider px-1 py-1">
        {failed && <RemoteDeviceLoadError />}
        {!devices && !failed && (
          <div role="status" aria-busy="true" className="grid gap-2 px-2 py-1">
            {Array.from({ length: 4 }, (_, index) => {
              return <Skeleton key={index} className="h-10 w-full" />;
            })}
          </div>
        )}
        {visible && visible.length > 0 && (
          <ul
            ref={sidebar ? monitor : undefined}
            aria-label={t(($) => {
              return $.remoteDevices.title;
            })}
          >
            {visible.map((device) => {
              return (
                <ComposerDeviceRow
                  key={device.id}
                  threadId={threadId}
                  device={device}
                  time={time}
                />
              );
            })}
          </ul>
        )}
        {visible?.length === 0 && (
          <div className="grid justify-items-center gap-2 px-2 py-5 text-center text-sm text-muted-foreground">
            <p>
              {devices?.length
                ? t(($) => {
                    return $.remoteDevices.noMatches;
                  })
                : t(($) => {
                    return $.remoteDevices.empty;
                  })}
            </p>
            {devices?.length === 0 && (
              <PopoverClose
                nativeButton={false}
                role="link"
                render={
                  <Link
                    pathname="/connectors"
                    options={{
                      searchParams: new URLSearchParams({
                        ...directoryParams,
                      }),
                    }}
                    className={buttonVariants({
                      size: "sm",
                      variant: "outline",
                    })}
                  />
                }
              >
                {t(($) => {
                  return $.remoteDevices.manage;
                })}
              </PopoverClose>
            )}
          </div>
        )}
      </div>
    </>
  );
}

function ComposerDeviceFooter() {
  const { t } = useTranslation();
  return (
    <footer className="shrink-0 border-t border-divider p-1">
      <PopoverClose
        nativeButton={false}
        role="link"
        render={
          <Link
            pathname="/connectors"
            options={deviceLink()}
            className="flex items-center gap-2 rounded-md px-2 py-2 text-sm hover:bg-state-hover"
          />
        }
      >
        <Settings2
          size={16}
          aria-hidden
          className="shrink-0 text-muted-foreground"
        />
        <span className="min-w-0 flex-1 truncate">
          {t(($) => {
            return $.remoteDevices.manage;
          })}
        </span>
        <ChevronRight
          size={14}
          aria-hidden
          className="shrink-0 text-muted-foreground"
        />
      </PopoverClose>
    </footer>
  );
}

function ComposerDeviceHeader({
  title,
  onBack,
}: {
  readonly title: string;
  readonly onBack: () => void;
}) {
  const { t } = useTranslation();
  const focusControl = useSet(focusDeviceMenuControl$);
  return (
    <header className="flex shrink-0 items-center gap-1 px-1 py-1">
      <Button
        ref={focusControl}
        type="button"
        variant="quiet"
        size="icon-sm"
        aria-label={t(($) => {
          return $.remoteControlSetup.back;
        })}
        onClick={onBack}
      >
        <ArrowLeft size={16} aria-hidden />
      </Button>
      <h3 className="min-w-0 flex-1 truncate text-sm font-semibold">{title}</h3>
      <PopoverClose
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            className="sm:hidden"
            aria-label={t(($) => {
              return $.workflows.common.close;
            })}
          />
        }
      >
        <X size={16} aria-hidden />
      </PopoverClose>
    </header>
  );
}

export function useComposerDevices() {
  const mount = useSet(mountRemoteDeviceDirectory$);
  const load = useLoadable(remoteDeviceDirectory$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const time = now();
  const allowed = devices?.filter((device) => {
    return deviceAccessAllowed(device, time);
  });
  const expiry = useDeviceExpiry(allowed);
  return { mount, load, devices, time, allowed, expiry };
}

export function ComposerRemoteDevicesMenu(
  props: Parameters<typeof LegacyDeviceMenu>[0],
) {
  const computers = useLastResolved(computersEnabled$);
  return computers ? (
    <ChatConnectorMenu {...props} footer={null} />
  ) : (
    <LegacyDeviceMenu {...props} />
  );
}
function LegacyDeviceMenu({
  signals,
  onOpenAddDialog,
}: {
  readonly signals: ComposerSignals;
  readonly onOpenAddDialog: () => void;
}) {
  const { t } = useTranslation();
  const { mount, load, devices, time, allowed, expiry } = useComposerDevices();
  const focusControl = useSet(focusDeviceMenuControl$);
  const ui = useGet(signals.connector.connectorUiState$);
  const setUi = useSet(signals.connector.updateConnectorUiState$);
  const closeTarget = useSet(signals.connector.chatAccess.closeTarget$);
  const showingDevices = ui.popoverPane === "devices";
  const title = t(($) => {
    return $.remoteDevices.title;
  });
  return (
    <div ref={mount} className="flex min-h-0 flex-1 flex-col overflow-y-auto">
      {expiry}
      <div
        className={cn(
          "min-h-0 flex-1 flex-col",
          showingDevices ? "hidden" : "flex",
        )}
      >
        <ChatConnectorMenu
          signals={signals}
          onOpenAddDialog={onOpenAddDialog}
          footer={
            <div className="shrink-0 border-t border-divider p-1">
              <PopoverItem
                ref={ui.popoverPane === "returned" ? focusControl : undefined}
                type="button"
                className="min-w-0"
                onClick={() => {
                  closeTarget();
                  setUi({ popoverPane: "devices" });
                }}
              >
                <span className="flex h-5 w-5 shrink-0 items-center justify-center text-muted-foreground">
                  <Monitor size={16} aria-hidden />
                </span>
                <span className="min-w-0 flex-1 truncate">{title}</span>
                {allowed && (
                  <span className="shrink-0 text-xs text-muted-foreground">
                    {t(
                      ($) => {
                        return $.remoteDevices.authorizedCount;
                      },
                      {
                        value: allowed.length,
                      },
                    )}
                  </span>
                )}
                <ChevronRight
                  size={14}
                  aria-hidden
                  className="shrink-0 text-muted-foreground"
                />
              </PopoverItem>
            </div>
          }
        />
      </div>
      {showingDevices && (
        <section aria-label={title} className="flex min-h-38 flex-1 flex-col">
          <ComposerDeviceHeader
            title={title}
            onBack={() => {
              setUi({ popoverPane: "returned" });
            }}
          />
          <ComposerDeviceList
            threadId={signals.threadId}
            devices={devices}
            failed={load.state === "hasError"}
            time={time}
            search={ui.deviceSearch}
            onSearchChange={(deviceSearch) => {
              return setUi({ deviceSearch });
            }}
          />
          <ComposerDeviceFooter />
        </section>
      )}
    </div>
  );
}
