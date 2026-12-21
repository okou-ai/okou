import { NodeActions } from "./remote-node-actions.tsx";
import {
  ServicePermissionButton,
  serviceSummary,
} from "./remote-service-permissions.tsx";
import { openThreadRemote$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";

import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { Button } from "@okouai/ui";

import { useLastResolved, useLoadable, useSet } from "ccstate-react";

import { now } from "../../lib/time.ts";

import {
  deviceAccessAllowed,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";

import { ComputerIdentity } from "./computer-identity.tsx";
import { computers$ } from "../../signals/computer-signals.ts";
import {
  OfflineNode,
  useDeviceHost,
  RemoteDevicePolicyControl,
  useDeviceExpiry,
} from "./remote-device-directory.tsx";

export function NodeShortcut({
  device,
  threadId,
  time,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly threadId?: string;
  readonly time: number;
}) {
  const open = useSet(openThreadRemote$);
  const paired = device.connections.find((c) => {
    return c.kind === "desktop";
  });
  const host = useDeviceHost(paired);
  const computers = useLastResolved(computers$);
  const computer = paired && computers?.get(paired.id);
  if (!paired || !computer) {
    return null;
  }
  const identity = (
    <ComputerIdentity computer={computer} className="min-w-0 flex-1 py-2" />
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
          {dashboard}
          <NodeActions device={device} connection={paired} time={time}>
            {(tab, Icon, label) => {
              return (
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
            }}
          </NodeActions>
        </>
      )}
      {device.services ? (
        <ServicePermissionButton
          device={device}
          summary={serviceSummary(device.services, time)}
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
export function useComposerDevices() {
  const mount = useSet(mountRemoteDeviceDirectory$);
  const load = useLoadable(remoteDeviceDirectory$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const time = now();
  const allowed = devices?.filter((device) => {
    return deviceAccessAllowed(device, time);
  });
  const expiry = useDeviceExpiry(allowed);
  return { mount, load, devices, time, expiry };
}
