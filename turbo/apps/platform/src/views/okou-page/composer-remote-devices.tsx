import { useDeviceAccessTime } from "./device-access-expiry.tsx";
import { NodeActions } from "./remote-node-actions.tsx";
import { ServicePermissionButton } from "./remote-service-permissions.tsx";
import { openThreadRemote$ } from "../../signals/chat-page/panel-coordinator.ts";

import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { Button } from "@okouai/ui";
import { useLastResolved, useLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";

import {
  canOpenBrowserPanel,
  computerCatalog$,
} from "../../signals/remote-device-directory.ts";

import {
  DeviceListIdentity,
  OfflineNode,
  useDeviceRow,
  useDeviceHost,
  RemoteDevicePolicyControl,
} from "./remote-device-directory.tsx";

export function NodeShortcut({
  device,
  connection: paired = device.connections[0],
  compact = false,
  threadId,
  time,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly connection?: RemoteDeviceConnection;
  readonly compact?: boolean;
  readonly threadId?: string;
  readonly time: number;
}) {
  const open = useSet(openThreadRemote$);
  const host = useDeviceHost(paired);
  const row = useDeviceRow(device, time);
  const offline = host?.status === "offline";
  function renderName(name: ReactNode, title: string) {
    if (offline) {
      return (
        <OfflineNode
          name={device.displayName}
          title={title}
          lastSeen={host.lastSeenAt}
        >
          {name}
        </OfflineNode>
      );
    }
    return (
      <button
        type="button"
        aria-label={title}
        className="flex min-w-0 items-center rounded-md text-left"
        onClick={() => {
          open(threadId, {
            deviceId: device.id,
            connectionId: paired.id,
            type: "dashboard",
          });
        }}
      >
        {name}
      </button>
    );
  }
  const actionable = offline || canOpenBrowserPanel(device, paired);
  const identity = (
    <DeviceListIdentity
      device={device}
      connection={paired}
      compact={compact}
      row={row}
      host={host}
      renderName={actionable ? renderName : undefined}
    />
  );
  if (compact) {
    return identity;
  }
  return (
    <div className="-mx-2 flex min-w-0 items-center gap-1 rounded-lg px-2 hover:bg-state-hover">
      {identity}
      <div className="flex gap-1 empty:hidden @lg:grid @lg:w-15 @lg:shrink-0 @lg:grid-cols-2 @lg:empty:grid">
        {!offline && (
          <NodeActions device={device} connection={paired} time={time}>
            {(tab, Icon, label) => {
              return (
                <Button
                  key={tab}
                  variant="quiet"
                  size="icon-xs"
                  className={
                    tab === "desktop" ? "@lg:col-start-2" : "@lg:col-start-1"
                  }
                  aria-label={label}
                  showTooltip
                  onClick={() => {
                    open(threadId, {
                      connectionId: paired.id,
                      type: tab,
                    });
                  }}
                >
                  <Icon size={16} aria-hidden />
                </Button>
              );
            }}
          </NodeActions>
        )}
      </div>
      {device.services ? (
        <ServicePermissionButton device={device} summary={row.summary} />
      ) : (
        <RemoteDevicePolicyControl device={device} enabled={row.allowed} />
      )}
    </div>
  );
}

export function useComposerDevices() {
  const load = useLoadable(computerCatalog$);
  const devices = useLastResolved(computerCatalog$);
  const time = useDeviceAccessTime();
  return { load, devices, time };
}
