import { MAX_COMPUTER_UPDATES } from "@okouai/api-contracts/validators/computer-version";
import {
  Button,
  Checkbox,
  cn,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { useGet, useSet, useLoadableState } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowUpCircle } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  type ComputerUpdate,
  computerUpdates$,
  selectedUpdates$,
  selectUpdates$,
  updateComputers$,
} from "../../signals/computer-updates.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

function canUpdate(item: ComputerUpdate) {
  return item.online === true && item.supportsRemoteUpdate;
}

function ComputerUpdateOption({
  item,
  selected,
}: {
  readonly item: ComputerUpdate;
  readonly selected: ReadonlySet<string>;
}) {
  const { t } = useTranslation();
  const select = useSet(selectUpdates$);
  const {
    deviceId,
    name,
    product,
    currentVersion,
    latest,
    supportsRemoteUpdate,
  } = item;
  const currentLabel = `v${currentVersion}`;
  const targetLabel = `v${latest}`;
  const checked = selected.has(deviceId);
  const disabled =
    !canUpdate(item) || (!checked && selected.size >= MAX_COMPUTER_UPDATES);
  return (
    <label
      className={cn(
        "flex min-w-0 cursor-default items-center gap-3 rounded-lg px-2 py-2 text-sm",
        disabled ? "text-muted-foreground" : "hover:bg-state-hover",
      )}
    >
      <Checkbox
        checked={checked}
        disabled={disabled}
        aria-label={name}
        onCheckedChange={(value) => {
          const next = new Set(selected);
          if (value) {
            next.add(deviceId);
          } else {
            next.delete(deviceId);
          }
          select([...next]);
        }}
      />
      <span className="min-w-0 flex-1">
        <span className="block wrap-anywhere font-medium">{name}</span>
        <span className="block text-xs text-muted-foreground">
          {currentLabel} → {targetLabel}
        </span>
        {!canUpdate(item) && (
          <span className="block text-xs text-muted-foreground">
            {t(($) => {
              return supportsRemoteUpdate
                ? item.online === null
                  ? $.remoteDevices.unavailable
                  : $.remoteDevices.updateOffline
                : product === "desktop"
                  ? $.remoteDevices.updateDesktopManually
                  : $.remoteDevices.updateNodeManually;
            })}
          </span>
        )}
      </span>
    </label>
  );
}

export function ComputerUpdatesDialog({
  updates,
}: {
  readonly updates: readonly ComputerUpdate[];
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const selected = useGet(selectedUpdates$);
  const select = useSet(selectUpdates$);
  const [request, send] = useLoadableSet(updateComputers$);
  const refreshing = useLoadableState(computerUpdates$) === "loading";
  const eligible = updates.filter(canUpdate);
  const unavailable = updates.filter((item) => {
    return !canUpdate(item);
  });
  const targets = eligible.filter((item) => {
    return selected.has(item.deviceId);
  });
  // Editing the visible selection must drop devices that went offline.
  const checked = new Set(
    targets.map(({ deviceId }) => {
      return deviceId;
    }),
  );
  const all = targets.length === eligible.length;
  return (
    <Dialog
      onOpenChange={() => {
        select([]);
      }}
    >
      <DialogTrigger
        render={
          <Button
            variant="ghost"
            size="xs"
            disabled={request.state === "loading"}
            className="shrink-0 gap-1 px-2 text-xs focus-visible:ring-inset focus-visible:ring-offset-0"
          />
        }
      >
        <ArrowUpCircle aria-hidden />
        {t(
          ($) => {
            return $.remoteDevices.updateCount;
          },
          { count: updates.length },
        )}
      </DialogTrigger>
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteDevices.updateDevices;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.updateWarning;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="grid max-h-80 gap-1">
          {eligible.length > MAX_COMPUTER_UPDATES && (
            <p className="text-sm text-muted-foreground">
              {t(
                ($) => {
                  return $.remoteDevices.updateLimit;
                },
                { limit: MAX_COMPUTER_UPDATES },
              )}
            </p>
          )}
          {eligible.length > 1 && eligible.length <= MAX_COMPUTER_UPDATES && (
            <label className="flex cursor-default items-center gap-3 rounded-lg px-2 py-2 text-sm hover:bg-state-hover">
              <Checkbox
                checked={all}
                indeterminate={!all && targets.length > 0}
                onCheckedChange={() => {
                  select(
                    all
                      ? []
                      : eligible.map(({ deviceId }) => {
                          return deviceId;
                        }),
                  );
                }}
              />
              {t(($) => {
                return $.chat.sharing.selectAll;
              })}
            </label>
          )}
          {[...eligible, ...unavailable].map((item) => {
            return (
              <ComputerUpdateOption
                item={item}
                key={item.deviceId}
                selected={checked}
              />
            );
          })}
        </DialogBody>
        <RemoteDialogFooter>
          <DialogClose render={<RemoteCancelButton />} />
          <DialogClose
            render={<Button disabled={!targets.length || refreshing} />}
            onClick={() => {
              detach(send(targets, signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.remoteDevices.confirmUpdate;
            })}
          </DialogClose>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
