import { NodeActions } from "../okou-page/remote-node-actions.tsx";
import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import type {
  RemoteDeviceDirectoryItem,
  RemoteServiceChange,
  RemoteDeviceAccess,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Dialog,
  DialogTrigger,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  SlidersHorizontal,
  ArrowLeft,
  ChevronRight,
  CircleSlash,
  Clock,
} from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { formatLocalDateTime } from "../../i18n/format.ts";
import { openThreadRemote$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  currentServiceAction,
  deviceAccessAllowed,
  mountRemoteHostStatus$,
  remoteDeviceAccessPending$,
  updateRemoteDeviceAccess$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ServiceDialogContent,
  serviceLabel,
  serviceSummary,
} from "../okou-page/remote-service-permissions.tsx";
import {
  useDeviceHost,
  OfflineNode,
  DeviceIdentity,
  useDeviceExpiry,
} from "../okou-page/remote-device-directory.tsx";
import { permissionDurationLabel } from "../okou-page/components/settings/permissions-dialog.tsx";

interface Props {
  readonly signals: ComposerSignals["folderAccess"];
  readonly device: RemoteDeviceDirectoryItem;
  readonly threadId: string | undefined;
  readonly connectionId: string;
  readonly path?: string;
}

export function FolderDeviceMenu({
  children,
  ...props
}: Props & { readonly children: ReactNode }) {
  return (
    <Popover>
      {props.path ? (
        <PopoverTrigger className="flex min-w-0 items-center gap-1 rounded-lg p-1 hover:bg-state-hover data-[popup-open]:bg-state-hover">
          {children}
        </PopoverTrigger>
      ) : (
        <TooltipTrigger
          render={<PopoverTrigger className="group rounded-lg" />}
        >
          {children}
        </TooltipTrigger>
      )}
      <PopoverContent
        side="top"
        align="start"
        sideOffset={5}
        className="w-64 max-w-[calc(100vw-1rem)] overflow-y-auto p-1"
      >
        <DeviceMenuContent {...props} />
      </PopoverContent>
    </Popover>
  );
}

function DeviceMenuContent({
  signals,
  device,
  threadId,
  connectionId,
  path,
}: Props) {
  const { t } = useTranslation();
  const mount = useSet(signals.mount$);
  const monitor = useSet(mountRemoteHostStatus$);
  const open = useSet(openThreadRemote$);
  const expiry = useDeviceExpiry([device]);
  const pane = useGet(signals.pane$);
  const show = useSet(signals.show$);
  const time = useGet(signals.time$);
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  const paired = device.connections.find((c) => {
    return c.kind === "desktop" && c.id === connectionId;
  });
  const host = useDeviceHost(paired);
  const offline = sidebar && host?.status === "offline";
  const identity = (
    <DeviceIdentity
      device={device}
      paired={paired}
      listRow={sidebar}
      path={path}
      className="min-w-0 flex-1"
    />
  );
  const individual = device.services && !device.unifiedAccess;
  const status = useAccessSummary(device, time);
  return (
    <div ref={mount}>
      {expiry}
      <div ref={monitor} className="mb-1 border-b border-divider pb-1">
        {offline ? (
          <div className="flex p-2">
            <OfflineNode name={device.displayName} lastSeen={host.lastSeenAt}>
              {identity}
            </OfflineNode>
          </div>
        ) : sidebar && paired ? (
          <PopoverClose
            className="flex w-full items-center gap-2 rounded-md p-2 text-left hover:bg-state-hover"
            onClick={() => {
              open(threadId, connectionId, device.displayName, "dashboard");
            }}
          >
            {identity}
            <span className="flex shrink-0 items-center gap-1 text-xs text-muted-foreground">
              {host?.ablyLatencyMs !== undefined &&
                t(
                  ($) => {
                    return $.remoteDevices.latencyMs;
                  },
                  { ms: host.ablyLatencyMs },
                )}
              <ChevronRight size={14} aria-hidden />
            </span>
          </PopoverClose>
        ) : (
          <div className="p-2">{identity}</div>
        )}
      </div>
      {pane === "actions" ? (
        <>
          {!offline && paired && (
            <div className="mb-1 border-b border-divider pb-1 empty:hidden">
              <NodeActions device={device} connection={paired} time={time}>
                {(tab, Icon, label) => {
                  return (
                    <PopoverClose
                      render={<PopoverItem />}
                      onClick={() => {
                        open(threadId, connectionId, device.displayName, tab);
                      }}
                    >
                      <Icon />
                      {label}
                    </PopoverClose>
                  );
                }}
              </NodeActions>
            </div>
          )}
          {sidebar && device.services ? (
            <Dialog>
              <DialogTrigger
                render={<PopoverItem disabled={!device.services.length} />}
              >
                <SlidersHorizontal />
                {t(($) => {
                  return $.connectors.permissions.permissions;
                })}
              </DialogTrigger>
              <ServiceDialogContent device={device} />
            </Dialog>
          ) : (
            <PopoverItem
              disabled={device.services?.length === 0}
              onClick={() => {
                show(
                  individual
                    ? "services"
                    : device.unifiedAccess
                      ? "mac"
                      : "device",
                );
              }}
            >
              <Clock />
              {t(($) => {
                return $.remoteDevices.quickAccess;
              })}
              <span className="ml-auto text-xs tabular-nums text-muted-foreground">
                {status}
              </span>
              <ChevronRight />
            </PopoverItem>
          )}
        </>
      ) : (
        <AccessChoices device={device} signals={signals} time={time} />
      )}
    </div>
  );
}

const durations = [
  ["1h", 1],
  ["2h", 2],
  ["24h", 24],
  ["7d", 168],
] as const;
function AccessChoices({
  device,
  signals,
  time,
}: Pick<Props, "device" | "signals"> & { readonly time: number }) {
  const { t } = useTranslation();
  const pane = useGet(signals.pane$);
  const show = useSet(signals.show$);
  const page = useGet(pageSignal$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  const [result, save] = useLoadableSet(updateRemoteDeviceAccess$);
  const back = (
    <PopoverItem
      disabled={pending}
      onClick={() => {
        show(
          pane === "services" || device.unifiedAccess || !device.services
            ? "actions"
            : "services",
        );
      }}
    >
      <ArrowLeft />
      {t(($) => {
        return $.remoteDevices.quickAccess;
      })}
    </PopoverItem>
  );
  if (pane === "services") {
    return (
      <>
        {back}
        {device.batchAccess && (
          <PopoverItem
            onClick={() => {
              show("all");
            }}
          >
            {t(($) => {
              return $.remoteDevices.allServices;
            })}
            <ChevronRight />
          </PopoverItem>
        )}
        {device.services?.map((policy) => {
          return (
            <PopoverItem
              key={policy.service}
              onClick={() => {
                show(policy.service);
              }}
            >
              {serviceLabel(policy.service)}
              <span className="ml-auto text-xs text-muted-foreground">
                {serviceSummary([policy], time, true)}
              </span>
              <ChevronRight />
            </PopoverItem>
          );
        })}
      </>
    );
  }
  if (pane === "actions") {
    return null;
  }
  const policy = device.services?.find((item) => {
    return pane === "mac" || item.service === pane;
  });
  if (
    pane === "device"
      ? device.services
      : pane === "all"
        ? !device.batchAccess
        : !policy || Boolean(device.unifiedAccess) !== (pane === "mac")
  ) {
    return back;
  }
  const allowed = policy
    ? currentServiceAction(policy, time) === "allow"
    : deviceAccessAllowed(device, time);
  const target = pane;
  async function change(
    duration: (typeof durations)[number] | "always" | "revoke",
  ) {
    const body = accessChange(target, duration);
    await save(device.id, body, page);
    page.throwIfAborted();
    show("actions");
  }
  return (
    <>
      {back}
      <div className="mb-1 border-b border-divider px-2 pb-1.5 text-xs text-muted-foreground">
        {pane === "device" || pane === "mac" || pane === "all"
          ? t(($) => {
              return $.remoteDevices.allServices;
            })
          : serviceLabel(pane)}
      </div>
      {device.batchAccess && (pane === "exec" || pane === "fs") && (
        <p className="px-2 py-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.fileAccessWarning;
          })}
        </p>
      )}
      <DurationOptions
        time={time}
        pending={pending}
        allowed={allowed}
        change={change}
      />
      {result.state === "hasError" && (
        <p role="alert" className="px-2 py-1 text-xs text-destructive">
          {t(($) => {
            return $.remoteDevices.saveFailed;
          })}
        </p>
      )}
    </>
  );
}

function useAccessSummary(device: RemoteDeviceDirectoryItem, time: number) {
  const { t } = useTranslation();
  const individual = device.services && !device.unifiedAccess;
  const until = device.unifiedAccess
    ? device.services?.[0]?.expiresAt
    : device.accessExpiresAt;
  const minutes = until ? Math.ceil((Date.parse(until) - time) / 60_000) : 0;
  const status =
    individual && device.services
      ? serviceSummary(device.services, time, device.batchAccess)
      : !deviceAccessAllowed(device, time)
        ? t(($) => {
            return $.remoteDevices.off;
          })
        : minutes > 0 && minutes < 60
          ? t(
              ($) => {
                return $.remoteDevices.minutesLeft;
              },
              { minutes },
            )
          : permissionDurationLabel({
              expiresAt: until ?? null,
              selected: undefined,
            });
  return status;
}

function accessChange(
  pane: RemoteServiceChange["service"] | "device",
  duration: (typeof durations)[number] | "always" | "revoke",
) {
  let body: RemoteServiceChange | RemoteDeviceAccess;
  if (pane === "device") {
    body =
      duration === "revoke"
        ? { mode: "denied" }
        : duration === "always"
          ? { mode: "always" }
          : { mode: "for", hours: duration[1] };
  } else {
    body =
      duration === "revoke"
        ? { service: pane, action: "ask" }
        : {
            service: pane,
            action: "allow",
            expiresIn: duration === "always" ? "always" : duration[0],
          };
  }
  return body;
}

function DurationOptions({
  time,
  pending,
  allowed,
  change,
}: {
  readonly time: number;
  readonly pending: boolean;
  readonly allowed: boolean;
  readonly change: (
    value: (typeof durations)[number] | "always" | "revoke",
  ) => Promise<void>;
}) {
  const { t } = useTranslation();
  return (
    <>
      {durations.map((duration) => {
        const [value, hours] = duration;
        const until = formatLocalDateTime(
          new Date(time + hours * 3_600_000).toISOString(),
        );
        return (
          <PopoverItem
            key={value}
            disabled={pending}
            onClick={() => {
              detach(change(duration), Reason.DomCallback);
            }}
          >
            {t(
              ($) => {
                return $.remoteDevices.allowDuration;
              },
              { duration: value },
            )}
            <span className="ml-auto text-xs tabular-nums text-muted-foreground">
              {until.slice(5)}
            </span>
          </PopoverItem>
        );
      })}
      <PopoverItem
        disabled={pending}
        onClick={() => {
          detach(change("always"), Reason.DomCallback);
        }}
      >
        {t(($) => {
          return $.connectors.permissions.allowDuration.always;
        })}
      </PopoverItem>
      {allowed && (
        <PopoverItem
          className="text-destructive"
          disabled={pending}
          onClick={() => {
            detach(change("revoke"), Reason.DomCallback);
          }}
        >
          <CircleSlash />
          {t(($) => {
            return $.remoteDevices.revoke;
          })}
        </PopoverItem>
      )}
    </>
  );
}
