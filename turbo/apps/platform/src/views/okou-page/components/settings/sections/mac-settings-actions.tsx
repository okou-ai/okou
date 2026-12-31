import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { ChevronDown } from "lucide-react";
import { useTranslation } from "react-i18next";
import type {
  ChromeStopRequest,
  DesktopComputer,
} from "../../../../../lib/desktop-chat.ts";
import { useDeviceAccessTime } from "../../../device-access-expiry.tsx";
import {
  applyMacSetting$,
  thisMac$,
} from "../../../../../signals/desktop-computer.ts";
import {
  invalidateRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../../../../signals/remote-device-directory.ts";
import {
  ServiceMenu,
  serviceSummary,
} from "../../../remote-service-permissions.tsx";

export function StopChromeButton({
  request,
  label,
  description,
}: {
  readonly request: ChromeStopRequest;
  readonly label: string;
  readonly description: string;
}) {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const apply = useSet(applyMacSetting$);
  if (!mac?.supportsInWindowSettings) {
    return null;
  }
  return (
    <Dialog key={request.action}>
      <DialogTrigger
        render={
          <Button variant="neutral" size="sm" disabled={mac.busy}>
            {label}
          </Button>
        }
      />
      <DialogContent
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <DialogTitle>{label}</DialogTitle>
          <DialogDescription>{description}</DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose
            render={
              <Button variant="outline" size="sm">
                {t(($) => {
                  return $.settings.shared.cancel;
                })}
              </Button>
            }
          />
          <DialogClose
            render={
              <Button
                size="sm"
                data-mac-setting={request.action}
                data-mac-profile={
                  request.action === "stopChromeProfile"
                    ? request.profileId
                    : undefined
                }
                disabled={mac.busy}
                onClick={() => {
                  apply(request);
                }}
              >
                {label}
              </Button>
            }
          />
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

// Resolve exactly this Mac in the authenticated directory. Use the same
// workspace policy, re-verification and write path as Remote devices.
export function MacAccessMenu({
  mac,
  label,
}: {
  readonly mac: DesktopComputer;
  readonly label: string;
}) {
  const { t } = useTranslation();
  const directory = useLoadable(remoteDeviceDirectory$);
  const time = useDeviceAccessTime();
  const retry = useSet(invalidateRemoteDeviceDirectory$);
  const device =
    directory.state === "hasData"
      ? directory.data.find((item) => {
          return item.connections.some((connection) => {
            return (
              (connection.kind === "desktop" ||
                connection.kind === "standalone") &&
              connection.id === mac.connectionId
            );
          });
        })
      : undefined;
  if (directory.state === "loading") {
    return (
      <Button variant="neutral" size="sm" disabled>
        {mac.access}
      </Button>
    );
  }
  if (!device?.services?.length) {
    return (
      <Button variant="neutral" size="sm" onClick={retry}>
        {t(($) => {
          return $.remoteDevices.retry;
        })}
      </Button>
    );
  }
  return (
    <ServiceMenu
      device={{
        ...device,
        services: device.services.filter((policy) => {
          return policy.service !== "forward";
        }),
      }}
      trigger={
        <Button
          variant="neutral"
          size="sm"
          aria-label={label}
          disabled={mac.settings?.accessUpdating}
        >
          {serviceSummary(device.services, time)}
          <ChevronDown />
        </Button>
      }
    />
  );
}
