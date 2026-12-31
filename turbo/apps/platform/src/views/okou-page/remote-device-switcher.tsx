import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import {
  Combobox,
  CommandEmpty,
  CommandInput,
  CommandItem,
  CommandList,
  MENU_ROW_HEIGHT_CLASS,
  Popover,
  PopoverContent,
  PopoverTrigger,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useLastLoadable, useSet } from "ccstate-react";
import { Check, Laptop, Smartphone } from "lucide-react";
import type { ReactElement } from "react";
import { useTranslation } from "react-i18next";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import { nodePanel } from "../../signals/remote-node.ts";
import { ComputerPresenceBadge } from "./computer-identity.tsx";
import {
  matchesRemoteDevice,
  RemoteDeviceLoadError,
  useDeviceHost,
} from "./remote-device-directory.tsx";

function DeviceOption({
  device,
  current,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly current: boolean;
}) {
  const { t } = useTranslation();
  const connection = device.connections[0];
  const host = useDeviceHost(connection);
  const select = useSet(nodePanel.switchDevice$);
  const Icon = connection?.kind === "android" ? Smartphone : Laptop;
  const offline = host?.status === "offline";
  return (
    <CommandItem
      value={device}
      aria-current={current || undefined}
      disabled={current || offline}
      className={cn(
        MENU_ROW_HEIGHT_CLASS,
        "gap-2 px-2",
        current && "data-[disabled]:opacity-100",
      )}
      onClick={() => {
        if (connection && !offline && !current) {
          select(
            device.id,
            device.connections.length === 1 ? connection.id : undefined,
          );
        }
      }}
    >
      <span className="grid size-4 shrink-0 text-muted-foreground">
        <Icon size={16} className="col-start-1 row-start-1" aria-hidden />
        {host && <ComputerPresenceBadge online={!offline} />}
      </span>
      <span
        dir="auto"
        className="min-w-0 flex-1 truncate"
        title={device.displayName}
      >
        {device.displayName}
      </span>
      {offline && (
        <span aria-hidden className="text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.offline;
          })}
        </span>
      )}
      {current && <Check size={16} aria-hidden />}
    </CommandItem>
  );
}

function DeviceList({ currentId }: { readonly currentId: string }) {
  const { t } = useTranslation();
  const catalog = useLastLoadable(computerCatalog$);
  if (catalog.state === "hasError") {
    return <RemoteDeviceLoadError />;
  }
  if (catalog.state === "loading") {
    return <Skeleton className="h-9" />;
  }
  const devices = catalog.data.filter((device) => {
    return device.connections.length > 0;
  });
  const search = t(($) => {
    return $.remoteDevices.find;
  });
  return (
    <Combobox
      inline
      open
      autoHighlight
      keepHighlight
      items={devices}
      itemToStringValue={(device) => {
        return device.displayName;
      }}
      filter={(device, query) => {
        const term = query.trim().toLocaleLowerCase();
        // Typing a common prefix should target a different device on Enter.
        return (
          !term ||
          (device.id !== currentId && matchesRemoteDevice(device, term))
        );
      }}
    >
      <CommandInput
        autoFocus
        aria-label={search}
        placeholder={search}
        wrapperClassName="m-1 mb-1.5"
      />
      <CommandEmpty className="empty:py-0">
        {t(($) => {
          return devices.length
            ? $.remoteDevices.noMatches
            : $.remoteDevices.empty;
        })}
      </CommandEmpty>
      <CommandList
        aria-label={search}
        className="min-h-0 max-h-72 overscroll-contain"
      >
        {(device: RemoteDirectoryDevice) => {
          return (
            <DeviceOption
              key={device.id}
              device={device}
              current={device.id === currentId}
            />
          );
        }}
      </CommandList>
    </Combobox>
  );
}

export function RemoteDeviceSwitcher({
  currentId,
  trigger,
}: {
  readonly currentId: string;
  readonly trigger: ReactElement;
}) {
  return (
    <Popover>
      <PopoverTrigger render={trigger} />
      <PopoverContent
        align="start"
        className="flex max-h-(--available-height) max-w-(--available-width) flex-col p-1"
      >
        <DeviceList currentId={currentId} />
      </PopoverContent>
    </Popover>
  );
}
