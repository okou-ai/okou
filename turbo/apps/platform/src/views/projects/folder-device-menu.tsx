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
  X,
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
  readonly cwd?: string;
  readonly inline?: boolean;
  readonly onRemove?: () => void;
  readonly accessOnly?: boolean;
}

export function FolderDeviceMenu({
  children,
  ...props
}: Props & { readonly children: ReactNode }) {
  return (
    <Popover>
      {props.inline || props.accessOnly ? (
        <PopoverTrigger className="group inline-flex max-w-full rounded-md align-middle">
          {children}
        </PopoverTrigger>
      ) : props.path ? (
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
        side={props.accessOnly ? "bottom" : "top"}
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
  cwd,
  inline,
  onRemove,
  accessOnly,
}: Props) {
  const { t } = useTranslation();
  const mount = useSet(signals.mount$);
  const monitor = useSet(mountRemoteHostStatus$);
  const open = useSet(openThreadRemote$);
  const target = { connectionId, name: device.displayName, cwd };
  const expiry = useDeviceExpiry([device]);
  const pane = useGet(signals.pane$);

  const time = useGet(signals.time$);
  const sidebarEnabled = useLastResolved(nodeSidebarEnabled$);
  const sidebar = inline || sidebarEnabled;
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
              open(threadId, { ...target, type: "dashboard" });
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
      {accessOnly ? (
        <AccessChoices
          accessOnly
          signals={signals}
          device={device}
          time={time}
        />
      ) : pane === "actions" ? (
        <>
          {!offline && paired && (
            <div className="mb-1 border-b border-divider pb-1 empty:hidden">
              <NodeActions device={device} connection={paired} time={time}>
                {(tab, Icon, label) => {
                  return (
                    <PopoverClose
                      render={<PopoverItem />}
                      onClick={() => {
                        open(threadId, { ...target, type: tab });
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
          <DevicePermissions
            device={device}
            signals={signals}
            time={time}
            dialog={Boolean(sidebar && !inline)}
          />
          {onRemove && (
            <div className="mt-1 border-t border-divider pt-1">
              <PopoverClose render={<PopoverItem />} onClick={onRemove}>
                <X />
                {t(($) => {
                  return $.remoteDevices.removeReference;
                })}
              </PopoverClose>
            </div>
          )}
        </>
      ) : (
        <AccessChoices device={device} signals={signals} time={time} />
      )}
    </div>
  );
}

// The clicked row is disabled or removed when the pane changes. Keep the
// popup as the keyboard owner so Escape dismisses only this layer.
function focusAccessPopup(button: HTMLButtonElement) {
  button
    .closest<HTMLElement>('[data-slot="popover-content"]')
    ?.focus({ preventScroll: true });
}

function DevicePermissions({
  device,
  signals,
  time,
  dialog,
}: Pick<Props, "device" | "signals"> & {
  readonly time: number;
  readonly dialog: boolean;
}) {
  const { t } = useTranslation();
  const show = useSet(signals.show$);
  const status = useAccessSummary(device, time);
  return dialog && device.services ? (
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
      onClick={(event) => {
        focusAccessPopup(event.currentTarget);
        show(accessPane(device));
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
  );
}

const durations = [
  ["1h", 1],
  ["2h", 2],
  ["24h", 24],
  ["7d", 168],
] as const;
function AccessBack({
  device,
  signals,
  pending,
}: Pick<Props, "device" | "signals"> & { readonly pending: boolean }) {
  const { t } = useTranslation();
  const pane = useGet(signals.pane$);
  const show = useSet(signals.show$);
  return (
    <PopoverItem
      disabled={pending}
      onClick={(event) => {
        focusAccessPopup(event.currentTarget);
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
}
function accessPane(device: RemoteDeviceDirectoryItem) {
  return device.unifiedAccess ? "mac" : device.services ? "services" : "device";
}

function useAccessNavigation(
  device: RemoteDeviceDirectoryItem,
  signals: Props["signals"],
  accessOnly: boolean | undefined,
  pending: boolean,
) {
  const selected = useGet(signals.pane$);
  const root = accessOnly && selected === "actions";
  return {
    pane: root ? accessPane(device) : selected,
    back: root ? null : (
      <AccessBack device={device} signals={signals} pending={pending} />
    ),
  };
}

function AccessChoices({
  device,
  signals,
  time,
  accessOnly,
}: Pick<Props, "device" | "signals" | "accessOnly"> & {
  readonly time: number;
}) {
  const { t } = useTranslation();
  const show = useSet(signals.show$);
  const page = useGet(pageSignal$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  const [result, save] = useLoadableSet(updateRemoteDeviceAccess$);
  const { pane, back } = useAccessNavigation(
    device,
    signals,
    accessOnly,
    pending,
  );
  if (pane === "services") {
    return (
      <>
        {back}
        {device.batchAccess && (
          <PopoverItem
            onClick={(event) => {
              focusAccessPopup(event.currentTarget);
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
              onClick={(event) => {
                focusAccessPopup(event.currentTarget);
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
      <AccessScope device={device} pane={pane} />
      <DurationOptions
        extendFrom={
          accessOnly && allowed
            ? (policy?.expiresAt ?? device.accessExpiresAt)
            : null
        }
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

function AccessScope({
  device,
  pane,
}: Pick<Props, "device"> & {
  readonly pane: RemoteServiceChange["service"] | "device";
}) {
  const { t } = useTranslation();
  return (
    <>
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
      {pane === "mac" && (
        <p className="px-2 py-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.macAccessScope;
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
  extendFrom,
  time,
  pending,
  allowed,
  change,
}: {
  readonly time: number;
  readonly pending: boolean;
  readonly extendFrom: string | null | undefined;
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
            disabled={
              pending ||
              Boolean(
                extendFrom &&
                time + hours * 3_600_000 <= Date.parse(extendFrom),
              )
            }
            onClick={(event) => {
              focusAccessPopup(event.currentTarget);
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
        onClick={(event) => {
          focusAccessPopup(event.currentTarget);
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
          onClick={(event) => {
            focusAccessPopup(event.currentTarget);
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
