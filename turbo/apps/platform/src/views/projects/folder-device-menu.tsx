import { computersEnabled$ } from "../../signals/computers.ts";
import { NodeActions } from "../okou-page/remote-node-actions.tsx";
import type {
  RemoteDeviceDirectoryItem,
  RemoteDeviceAccess,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { X, ArrowLeft, ChevronRight, CircleSlash, Clock } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { formatLocalDateTime } from "../../i18n/format.ts";
import { openThreadRemote$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  deviceAccessAllowed,
  mountRemoteHostStatus$,
  remoteDeviceAccessPending$,
  updateRemoteDeviceAccess$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ServiceChoices } from "../okou-page/remote-service-permissions.tsx";
import {
  useDeviceHost,
  OfflineNode,
  DeviceIdentity,
  useDeviceExpiry,
} from "../okou-page/remote-device-directory.tsx";
import { ComputerIdentity } from "../okou-page/computer-identity.tsx";
import { computers$ } from "../../signals/computer-signals.ts";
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
  const sidebarEnabled = useLastResolved(computersEnabled$);
  const sidebar = inline || sidebarEnabled;
  const paired = device.connections.find((c) => {
    return c.kind === "desktop" && c.id === connectionId;
  });
  const host = useDeviceHost(paired);
  const offline = sidebar && host?.status === "offline";
  const computer = useLastResolved(computers$)?.get(connectionId);
  const identity = sidebar ? (
    computer && (
      <ComputerIdentity
        computer={computer}
        path={path}
        className="min-w-0 flex-1"
      />
    )
  ) : (
    <DeviceIdentity
      device={device}
      paired={paired}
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
          <DevicePermissions device={device} signals={signals} time={time} />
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
}: Pick<Props, "device" | "signals"> & {
  readonly time: number;
}) {
  const { t } = useTranslation();
  const show = useSet(signals.show$);
  const status = useAccessSummary(device, time);
  if (device.services) {
    return (
      <>
        <div className="px-2 py-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.quickAccess;
          })}
        </div>
        <ServiceChoices device={device} inline />
      </>
    );
  }
  return (
    <PopoverItem
      onClick={(event) => {
        focusAccessPopup(event.currentTarget);
        show("device");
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
  if (device.services) {
    return <ServiceChoices device={device} inline />;
  }
  const allowed = deviceAccessAllowed(device, time);
  const expiresAt = device.accessExpiresAt;
  async function change(
    duration: (typeof durations)[number] | "always" | "revoke",
  ) {
    const body: RemoteDeviceAccess =
      duration === "revoke"
        ? { mode: "denied" }
        : duration === "always"
          ? { mode: "always" }
          : { mode: "for", hours: duration[1] };
    await save(device.id, body, page);
    page.throwIfAborted();
    show("actions");
  }
  return (
    <>
      {!accessOnly && (
        <PopoverItem
          disabled={pending}
          onClick={(event) => {
            focusAccessPopup(event.currentTarget);
            show("actions");
          }}
        >
          <ArrowLeft />
          {t(($) => {
            return $.remoteDevices.quickAccess;
          })}
        </PopoverItem>
      )}
      <DurationOptions
        extendFrom={accessOnly && allowed ? expiresAt : null}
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
  const until = device.accessExpiresAt;
  const minutes = until ? Math.ceil((Date.parse(until) - time) / 60_000) : 0;
  const status = !deviceAccessAllowed(device, time)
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
