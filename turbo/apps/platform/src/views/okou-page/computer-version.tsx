import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  computerReleases$,
  updateComputer$,
} from "../../signals/computer-updates.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

export function ComputerVersion({
  device,
  online,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly online: boolean;
}) {
  const { t } = useTranslation();
  const releases = useLastLoadable(computerReleases$);
  const signal = useGet(pageSignal$);
  const [request, update] = useLoadableSet(updateComputer$);
  const software = device.software;
  if (!software) {
    return null;
  }
  const { version, product, supportsRemoteUpdate } = software;
  const latest = releases.state === "hasData" ? releases.data[product] : null;
  const label = `v${version}`;
  if (device.sharedWithMe || !latest || !hasComputerUpdate(version, latest)) {
    return (
      <span className="max-w-full truncate text-xs text-muted-foreground">
        {label}
      </span>
    );
  }
  // An accepted update ends when the updated computer re-registers: its
  // Ably notification reloads the directory and this row's version.
  if (
    request.state === "loading" ||
    (request.state === "hasData" && request.data)
  ) {
    return (
      <span role="status" className="text-xs text-muted-foreground">
        {t(($) => {
          return $.remoteDevices.updating;
        })}
      </span>
    );
  }
  const title = t(
    ($) => {
      return $.remoteDevices.updateTitle;
    },
    {
      name: device.displayName,
    },
  );
  const targetLabel = `v${latest}`;
  const canUpdate = online && supportsRemoteUpdate;
  const failed =
    request.state === "hasError" ||
    (request.state === "hasData" && request.data === false);
  return (
    <Dialog>
      <DialogTrigger
        className="inline-flex min-h-7 max-w-full items-center gap-1.5 rounded text-xs text-muted-foreground hover:text-foreground"
        aria-label={title}
        title={title}
      >
        <span className="truncate">{label}</span>
        <span
          className="size-1.5 shrink-0 rounded-full bg-destructive"
          aria-hidden
        />
      </DialogTrigger>
      {failed && (
        <span className="text-xs text-destructive" role="alert">
          {t(($) => {
            return $.remoteDevices.updateUnconfirmed;
          })}
        </span>
      )}
      <DialogContent maxWidth="sm">
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription>
            {label} → {targetLabel}
          </DialogDescription>
        </DialogHeader>
        <DialogBody>
          <p className="text-sm">
            {!supportsRemoteUpdate
              ? product === "desktop"
                ? t(($) => {
                    return $.remoteDevices.updateDesktopManually;
                  })
                : t(($) => {
                    return $.remoteDevices.updateNodeManually;
                  })
              : online
                ? t(($) => {
                    return $.remoteDevices.updateWarning;
                  })
                : t(($) => {
                    return $.remoteDevices.updateOffline;
                  })}
          </p>
        </DialogBody>
        <RemoteDialogFooter>
          {canUpdate ? (
            <>
              <DialogClose render={<RemoteCancelButton />} />
              <DialogClose
                render={<Button />}
                onClick={() => {
                  detach(
                    update(device.id, version, signal),
                    Reason.DomCallback,
                  );
                }}
              >
                {t(($) => {
                  return $.remoteDevices.confirmUpdate;
                })}
              </DialogClose>
            </>
          ) : (
            <DialogClose render={<Button />}>
              {t(($) => {
                return $.actions.close;
              })}
            </DialogClose>
          )}
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
