import { Collapsible } from "@base-ui/react/collapsible";
import { ServiceMenu } from "./remote-service-permissions.tsx";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { Button, Input, Skeleton, buttonVariants, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  ChevronDown,
  ChevronRight,
  Laptop,
  Monitor,
  SlidersHorizontal,
  Smartphone,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ToolPanel } from "../../signals/chat-page/tool-panel.ts";
import { createComputerUseGuideSignals } from "../../signals/computer-use-setup.ts";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { ComputerUseDownloadDialog } from "./computer-use-download-dialog.tsx";
import {
  mountRemoteHostStatus$,
  deviceAccessAllowed,
} from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";

import {
  NodeShortcut,
  useComposerDevices,
} from "./composer-remote-devices.tsx";
import {
  connectionLabel,
  ComputerGroups,
  deviceLink,
  matchesRemoteDevice,
  RemoteDeviceLoadError,
  RemoteDevicePolicyControl,
} from "./remote-device-directory.tsx";

function DeviceDetails({
  device,
  enabled,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly enabled: boolean;
}) {
  const { t } = useTranslation();
  return (
    <>
      <Link
        pathname="/computers"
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
        return (
          <div key={connection.id} className="flex items-center gap-1">
            <Link
              pathname="/computers"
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
              {connection.kind === "android" ? (
                <Smartphone size={16} className="shrink-0" aria-hidden />
              ) : (
                <Laptop size={16} className="shrink-0" aria-hidden />
              )}
              <span className="min-w-0 flex-1 truncate">
                {connection.displayName}
              </span>
              <span className="text-xs text-muted-foreground">
                {connectionLabel(connection.kind)}
              </span>
              <ChevronRight size={14} aria-hidden />
            </Link>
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
  toggle,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly expanded: boolean;
  readonly time: number;
  readonly toggle: (id: string) => void;
}) {
  const { t } = useTranslation();
  const enabled = deviceAccessAllowed(device, time);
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
              <Laptop aria-hidden />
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
          <ServiceMenu
            device={device}
            trigger={
              <Button
                variant="quiet"
                size="xs"
                className="col-start-2 row-start-1 gap-1.5 px-2 text-xs font-normal"
                aria-label={t(
                  ($) => {
                    return $.connectors.permissions.title;
                  },
                  { connector: device.displayName },
                )}
              >
                <SlidersHorizontal
                  aria-hidden
                  className="text-muted-foreground hidden @[340px]:block"
                />
                {t(($) => {
                  return $.connectorChatAccess.permissions;
                })}
              </Button>
            }
          />
        )}
      </div>
      <Collapsible.Panel className="border-t border-border/50 p-2">
        <DeviceDetails device={device} enabled={enabled} />
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function DeviceList({
  thread,
  search,
}: {
  readonly thread: ToolPanel;
  readonly search: string;
}) {
  const { t } = useTranslation();
  const { mount, devices, load, expiry, time } = useComposerDevices();
  const panel = thread.panel.computers;
  const monitor = useSet(mountRemoteHostStatus$);
  const id = useGet(panel.deviceId$);
  const toggle = useSet(panel.toggleDevice$);
  const term = search.trim().toLocaleLowerCase();
  const matches =
    devices?.filter((device) => {
      return matchesRemoteDevice(device, term);
    }) ?? [];
  const renderDevice = (device: RemoteDirectoryDevice) => {
    if (device.connections.length > 0) {
      return (
        <NodeShortcut
          key={device.id}
          device={device}
          threadId={thread.threadId || undefined}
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
        toggle={toggle}
      />
    );
  };
  return (
    <section ref={mount}>
      {expiry}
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
        <div ref={monitor} className="min-w-0">
          <ComputerGroups devices={matches}>{renderDevice}</ComputerGroups>
        </div>
      )}
    </section>
  );
}

const guide = createComputerUseGuideSignals("computers-panel");
export function ComputersPanel({ thread }: { readonly thread: ToolPanel }) {
  const { t } = useTranslation();
  const panel = thread.panel.computers;
  const mount = useSet(panel.mount$);
  const search = useGet(panel.search$);
  const change = useSet(panel.searchDevices$);
  const connect = useSet(guide.setComputerUseDownloadDialogOpen$);
  const showGuide = useGet(guide.computerUseDownloadDialogOpen$);
  const label = t(($) => {
    return $.remoteDevices.find;
  });
  return (
    <div ref={mount} className="flex min-h-0 flex-1 flex-col">
      {showGuide && (
        <ComputerUseDownloadDialog
          open
          downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
          onOpenChange={connect}
        />
      )}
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
      </PageScrollArea>
      <footer className="flex shrink-0 flex-wrap gap-1 border-t border-divider p-2">
        <Button
          variant="quiet"
          size="sm"
          onClick={() => {
            connect(true);
          }}
        >
          <Monitor size={16} />
          {t(($) => {
            return $.remoteDevices.addNode;
          })}
        </Button>
      </footer>
    </div>
  );
}
