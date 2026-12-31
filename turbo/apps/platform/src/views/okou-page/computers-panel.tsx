import { Collapsible } from "@base-ui/react/collapsible";
import { ServiceMenu } from "./remote-service-permissions.tsx";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import {
  PanelBody,
  PanelFooter,
  Button,
  Skeleton,
  buttonVariants,
  cn,
} from "@okouai/ui";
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
import { SearchField } from "./search-field.tsx";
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
  DeviceListIdentity,
  useDeviceRow,
  deviceLink,
  matchesRemoteDevice,
  RemoteDeviceLoadError,
  SavedComputers,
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
  const row = useDeviceRow(device, time);
  return (
    <Collapsible.Root
      className="@container"
      open={expanded}
      onOpenChange={() => {
        toggle(device.id);
      }}
    >
      <div className="-mx-2 flex min-w-0 items-center gap-1 rounded-lg px-2 hover:bg-state-hover">
        <DeviceListIdentity
          device={device}
          row={row}
          renderName={(name) => {
            return (
              <Collapsible.Trigger className="flex min-w-0 items-center gap-1 rounded-md text-left">
                {name}
                {expanded ? (
                  <ChevronDown size={14} aria-hidden />
                ) : (
                  <ChevronRight size={14} aria-hidden />
                )}
              </Collapsible.Trigger>
            );
          }}
        />
        {device.services && (
          <ServiceMenu
            device={device}
            trigger={
              <Button
                variant="quiet"
                size="xs"
                className="shrink-0 gap-1.5 px-2 text-xs font-normal"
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
        <DeviceDetails device={device} enabled={row.allowed} />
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
  const { devices, load, time } = useComposerDevices();
  const panel = thread.panel.computers;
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
    <section>
      {load.state === "hasError" && (
        <SavedComputers error={load.error} term={term}>
          <RemoteDeviceLoadError />
        </SavedComputers>
      )}
      {load.state === "loading" && !devices && (
        <SavedComputers term={term}>
          <Skeleton className="h-20 w-full" />
        </SavedComputers>
      )}
      {load.state === "hasData" && !matches.length && (
        <p className="p-2 text-sm text-muted-foreground">
          {t(($) => {
            return term ? $.remoteDevices.noMatches : $.remoteDevices.empty;
          })}
        </p>
      )}
      {load.state !== "hasError" && matches.length > 0 && (
        <div className="min-w-0">
          <ComputerGroups devices={matches} surface="panel" searching={!!term}>
            {renderDevice}
          </ComputerGroups>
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
    <PanelBody scrollable={false} ref={mount} className="flex flex-col">
      {showGuide && (
        <ComputerUseDownloadDialog
          open
          downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
          onOpenChange={connect}
        />
      )}
      <div className="mx-4 my-3">
        <SearchField label={label} value={search} onChange={change} />
      </div>
      <PageScrollArea className="overscroll-contain px-4 pb-3">
        <DeviceList thread={thread} search={search} />
      </PageScrollArea>
      <PanelFooter className="flex flex-wrap gap-1 border-t border-divider p-2">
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
      </PanelFooter>
    </PanelBody>
  );
}
