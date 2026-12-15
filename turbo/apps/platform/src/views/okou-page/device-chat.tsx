import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@okouai/ui";
import { Clock, ChevronDown } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  deviceAccessAllowed,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import {
  closeDeviceChat$,
  deviceChat$,
  dialogAccess,
} from "../../signals/okou-page/device-chat.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { now } from "../../lib/time.ts";
import { formatLocalDateTime } from "../../i18n/format.ts";
import { ChatComposer } from "./composer.tsx";
import { FolderDeviceMenu } from "../projects/folder-device-menu.tsx";
import { useDeviceExpiry } from "./remote-device-directory.tsx";
import { serviceSummary, consistent } from "./remote-service-permissions.tsx";

function DeviceAccess({ composer }: { readonly composer: ComposerSignals }) {
  const chips = useGet(composer.editor.deviceChips$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const ids = new Set(
    chips.map((chip) => {
      return chip.deviceId;
    }),
  );
  const selected =
    devices?.filter((device) => {
      return ids.has(device.id);
    }) ?? [];
  const expiry = useDeviceExpiry(selected);
  return (
    <>
      {expiry}
      {selected.map((device) => {
        return (
          <AccessRow
            key={device.id}
            device={device}
            named={selected.length > 1}
          />
        );
      })}
    </>
  );
}

function AccessRow({
  device,
  named,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly named: boolean;
}) {
  const { t } = useTranslation();
  const time = now();
  const connection = device.connections.find((item) => {
    return item.kind === "desktop";
  });
  if (!connection) {
    return null;
  }
  const mixed = device.services && !consistent(device.services, time);
  const until = device.services?.[0]?.expiresAt ?? device.accessExpiresAt;
  const allowed = deviceAccessAllowed(device, time);
  const status =
    mixed && device.services
      ? serviceSummary(device.services, time)
      : !allowed
        ? t(($) => {
            return $.remoteDevices.accessOff;
          })
        : until
          ? t(
              ($) => {
                return $.remoteDevices.accessUntil;
              },
              { time: formatLocalDateTime(until) },
            )
          : t(($) => {
              return $.remoteDevices.alwaysAllowed;
            });
  return (
    <div className="flex flex-wrap items-center gap-1.5 text-sm text-muted-foreground">
      <Clock size={15} aria-hidden />
      {named && <span className="max-w-40 truncate">{device.displayName}</span>}
      {t(($) => {
        return $.remoteDevices.agentAccess;
      })}{" "}
      {status}
      {device.services?.length !== 0 && (
        <div className="ml-auto">
          <FolderDeviceMenu
            accessOnly
            signals={dialogAccess}
            threadId={undefined}
            device={device}
            connectionId={connection.id}
          >
            <span className="inline-flex h-7 items-center gap-1 rounded-lg border border-control-border px-2 text-xs text-foreground hover:bg-state-hover">
              {allowed && until && !mixed
                ? t(($) => {
                    return $.remoteDevices.extendAccess;
                  })
                : t(($) => {
                    return $.connectors.permissions.permissions;
                  })}
              <ChevronDown size={14} aria-hidden />
            </span>
          </FolderDeviceMenu>
        </div>
      )}
    </div>
  );
}
export function DeviceChatDialog() {
  const { t } = useTranslation();
  const composer = useGet(deviceChat$);
  const close = useSet(closeDeviceChat$);
  if (!composer) {
    return null;
  }
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        smMaxWidth="xl"
        contentClassName="grid-cols-[minmax(0,1fr)] gap-4 p-5"
      >
        <DialogHeader>
          <DialogTitle className="text-base font-semibold">
            {t(($) => {
              return $.chat.newChat;
            })}
          </DialogTitle>
          <DeviceAccess composer={composer} />
        </DialogHeader>
        <div data-chat-composer className="w-full min-w-0">
          <ChatComposer signals={composer} showPendingItems={false} />
        </div>
      </DialogContent>
    </Dialog>
  );
}
