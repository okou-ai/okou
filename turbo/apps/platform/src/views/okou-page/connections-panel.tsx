import { ComputerUsageLink } from "./computers-directory.tsx";
import {
  computerDirectoryPath$,
  computersEnabled$,
} from "../../signals/computers.ts";
import { computerSidebarEnabled$ } from "../../signals/remote-node.ts";
import { Collapsible } from "@base-ui/react/collapsible";
import { now } from "../../lib/time.ts";
import { ServiceDialogContent } from "./remote-service-permissions.tsx";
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
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  ChevronDown,
  ChevronRight,
  Monitor,
  Plus,
  Settings2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openThreadRemote$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import {
  mountRemoteHostStatus$,
  deviceAccessAllowed,
} from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";
import {
  PermissionsAction,
  SidebarConnectors,
} from "./chat-connector-menu.tsx";
import {
  NodeShortcut,
  useComposerDevices,
} from "./composer-remote-devices.tsx";
import {
  connectionIcons,
  connectionKindLabel,
  ComputerGroups,
  deviceLink,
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
  const directoryPath =
    useLastResolved(computerDirectoryPath$) ?? "/connectors";
  const { t } = useTranslation();
  const openDesktop = useSet(openThreadRemote$);
  return (
    <>
      <Link
        pathname={directoryPath}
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
              pathname={directoryPath}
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
                deviceAccessAllowed(device, now(), "desktop")) && (
                <Button
                  size="sm"
                  variant="quiet"
                  onClick={() => {
                    openDesktop(
                      threadId,
                      connection.id,
                      device.displayName,
                      "desktop",
                    );
                  }}
                >
                  {t(($) => {
                    return $.remoteDesktop.title;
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
  const enabled = deviceAccessAllowed(device, time);
  const Icon = connectionIcons[device.connections[0]?.kind ?? "desktop"];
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
            <span
              className="truncate text-sm font-medium"
              title={device.displayName}
            >
              {device.displayName}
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
  const directoryPath =
    useLastResolved(computerDirectoryPath$) ?? "/connectors";
  const { t } = useTranslation();
  const computers = useLastResolved(computersEnabled$);
  const { mount, devices, load, expiry, time } = useComposerDevices();
  const panel = thread.composer.connector.chatAccess.panel;
  const sidebar = useLastResolved(computerSidebarEnabled$);
  const monitor = useSet(mountRemoteHostStatus$);
  const id = useGet(panel.deviceId$);
  const toggle = useSet(panel.toggleDevice$);
  const term = search.trim().toLocaleLowerCase();
  const matches =
    devices?.filter((device) => {
      return matchesRemoteDevice(device, term);
    }) ?? [];
  const renderDevice = (device: RemoteDeviceDirectoryItem) => {
    if (
      sidebar &&
      device.connections.some((c) => {
        return c.kind === "desktop";
      })
    ) {
      return (
        <NodeShortcut
          key={device.id}
          device={device}
          threadId={thread.threadId}
          time={time}
        />
      );
    }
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
  };
  return (
    <section ref={mount}>
      {expiry}
      <div className="flex items-center gap-2">
        <h3 className="min-w-0 flex-1 text-sm font-medium">
          {t(($) => {
            return computers ? $.computers.okou : $.remoteDevices.title;
          })}
        </h3>
        <Link
          pathname={directoryPath}
          options={computers ? undefined : deviceLink()}
          aria-label={t(($) => {
            return $.remoteDevices.manage;
          })}
          className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
        >
          <Settings2 size={16} />
        </Link>
      </div>
      {computers && <ComputerUsageLink />}
      {load.state === "hasError" && <RemoteDeviceLoadError />}
      {load.state === "loading" && !devices && (
        <Skeleton className="h-20 w-full" />
      )}
      {load.state === "hasData" && !matches.length && (
        <p className="p-2 text-sm text-muted-foreground">
          {t(($) => {
            return term ? $.remoteDevices.noMatches : $.remoteDevices.empty;
          })}
        </p>
      )}
      {matches.length > 0 && (
        <div
          ref={sidebar ? monitor : undefined}
          className={
            computers
              ? "min-w-0 pt-3"
              : "min-w-0 divide-y divide-divider rounded-xl border border-divider bg-card"
          }
        >
          {computers ? (
            <ComputerGroups devices={matches}>{renderDevice}</ComputerGroups>
          ) : (
            matches.map(renderDevice)
          )}
        </div>
      )}
    </section>
  );
}

export function ConnectionsPanel({
  thread,
  remote,
}: {
  readonly remote: boolean;
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const signals = thread.composer;
  const panel = signals.connector.chatAccess.panel;
  const mount = useSet(panel.mount$);
  const connectorsRef = useSet(panel.connectorsRef$);
  const search = useGet(panel.search$);
  const change = useSet(panel.searchConnections$);
  const sidebar = useLastResolved(computerSidebarEnabled$);
  const add = useSet(signals.connector.openAddConnectorsDialog$);
  const connect = useSet(signals.computer.setComputerUseDownloadDialogOpen$);
  const trigger = useSet(signals.connector.setTriggerRef$);
  const label = t(($) => {
    return remote ? $.remoteDevices.find : $.connectors.catalog.search;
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
        {remote ? (
          <DeviceList thread={thread} search={search} />
        ) : (
          <div ref={connectorsRef}>
            <SidebarConnectors signals={signals} search={search} />
          </div>
        )}
      </PageScrollArea>
      <footer className="flex shrink-0 flex-wrap gap-1 border-t border-divider p-2">
        {!remote ? (
          <Button ref={trigger} variant="quiet" size="sm" onClick={add}>
            <Plus size={16} />
            {t(($) => {
              return $.chat.connectors.addConnectors;
            })}
          </Button>
        ) : (
          <Button
            variant="quiet"
            size="sm"
            onClick={() => {
              connect(true);
            }}
          >
            <Monitor size={16} />
            {t(($) => {
              return sidebar
                ? $.remoteDevices.addNode
                : $.chat.computerUse.connectMyComputer;
            })}
          </Button>
        )}
      </footer>
    </div>
  );
}
