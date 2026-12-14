import { ApiError } from "../../lib/api-error.ts";
import type {
  RemoteDeviceDirectoryItem,
  RemoteServicePolicy,
  RemoteServiceChange,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  Tooltip,
  TooltipProvider,
  TooltipContent,
  TooltipTrigger,
  Dialog,
  DialogTrigger,
  DialogHeader,
  DialogContent,
  DialogTitle,
  DialogDescription,
  DialogBody,
  DialogFooter,
  DialogClose,
} from "@okouai/ui";
import { SlidersHorizontal } from "lucide-react";
import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";

import { now } from "../../lib/time.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  deviceAccessAllowed,
  currentServiceAction,
  remoteDeviceAccessPending$,
  updateRemoteDeviceAccess$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { PermissionPolicyToggle } from "./components/settings/permission-policy-toggle.tsx";
import {
  PermissionAllowDurationDropdown,
  permissionDurationLabel,
} from "./components/settings/permissions-dialog.tsx";

export function serviceLabel(service: RemoteServicePolicy["service"]) {
  switch (service) {
    case "resources": {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.resources;
      });
    }
    case "exec": {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.exec;
      });
    }
    case "fs": {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.fs;
      });
    }
    case "desktop": {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.desktop;
      });
    }
    case "forward": {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.forward;
      });
    }
  }
}
function consistent(services: RemoteServicePolicy[], time: number) {
  const first = services[0];
  return (
    first &&
    services.every((item) => {
      const action = currentServiceAction(item, time);
      return (
        action === currentServiceAction(first, time) &&
        (action !== "allow" || first.expiresAt === item.expiresAt)
      );
    })
  );
}

export function serviceSummary(
  services: RemoteServicePolicy[],
  time: number,
  unified?: boolean,
) {
  const policy = services[0];
  if (unified && policy && consistent(services, time)) {
    const action = currentServiceAction(policy, time);
    if (action === "allow") {
      return permissionDurationLabel({
        expiresAt: policy.expiresAt,
        selected: undefined,
      });
    }
    return i18n.t(($) => {
      return action === "deny"
        ? $.connectors.permissions.actions.deny
        : $.remoteDevices.ask;
    });
  }
  const allowed = services.filter((policy) => {
    return currentServiceAction(policy, time) === "allow";
  }).length;
  return i18n.t(
    ($) => {
      return $.remoteDevices.serviceCount;
    },
    { allowed, total: services.length },
  );
}

function ServiceRow({
  policy,
  batch,
  mixed,
  pending,
  change,
}: {
  readonly policy: RemoteServicePolicy;
  readonly batch?: "mac" | "all";
  readonly mixed?: boolean;
  readonly pending: boolean;
  readonly change: (body: RemoteServiceChange) => void;
}) {
  const { t } = useTranslation();
  const { expiresAt } = policy;
  const service = batch ?? policy.service;
  const label = batch
    ? t(($) => {
        return $.remoteDevices.agentAccess;
      })
    : serviceLabel(policy.service);
  const action = mixed ? "mixed" : currentServiceAction(policy, now());
  return (
    <div
      role="group"
      aria-label={label}
      className="flex flex-wrap items-center justify-between gap-2 py-3"
    >
      <span className="text-sm font-medium">{label}</span>
      <div className="flex flex-wrap items-center gap-2">
        {action === "allow" && (
          <PermissionAllowDurationDropdown
            permission={label}
            label={permissionDurationLabel({ expiresAt, selected: undefined })}
            selected={undefined}
            allowAlwaysActive={!expiresAt}
            saving={pending}
            onSelect={(expiresIn) => {
              change({ service, action: "allow", expiresIn });
            }}
          />
        )}
        <Button
          size="xs"
          variant={action === "ask" ? "outline" : "quiet"}
          disabled={pending || action === "ask"}
          aria-pressed={action === "ask"}
          onClick={() => {
            change({ service, action: "ask" });
          }}
        >
          {t(($) => {
            return $.remoteDevices.ask;
          })}
        </Button>
        <PermissionPolicyToggle
          policy={action}
          disabled={pending}
          onAllow={() => {
            if (action !== "allow") {
              change({ service, action: "allow", expiresIn: "1h" });
            }
          }}
          onDeny={() => {
            if (action !== "deny") {
              change({ service, action: "deny" });
            }
          }}
        />
      </div>
    </div>
  );
}

export function ServiceDialogContent({
  device,
  selectFolder,
}: {
  readonly selectFolder?: () => void;
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  const [result, save] = useLoadableSet(updateRemoteDeviceAccess$);
  const first = device.services?.[0];
  const batch = device.batchAccess
    ? "all"
    : device.unifiedAccess
      ? "mac"
      : undefined;
  function change(body: RemoteServiceChange) {
    detach(save(device.id, body, signal), Reason.DomCallback);
  }
  return (
    <DialogContent maxWidth="lg">
      <DialogHeader>
        <DialogTitle>{device.displayName}</DialogTitle>
        <DialogDescription>
          {t(($) => {
            return batch
              ? $.remoteDevices.macAccessScope
              : $.remoteDevices.accessScope;
          })}
        </DialogDescription>
      </DialogHeader>
      <DialogBody>
        <div className="divide-y divide-divider">
          {batch && first && (
            <ServiceRow
              policy={first}
              batch={batch}
              mixed={device.services && !consistent(device.services, now())}
              pending={pending}
              change={change}
            />
          )}
          {!device.unifiedAccess &&
            device.services?.map((policy) => {
              return (
                <ServiceRow
                  key={policy.service}
                  policy={policy}
                  pending={pending}
                  change={change}
                />
              );
            })}
        </div>
        {!device.unifiedAccess && (
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return device.batchAccess
                ? $.remoteDevices.fileAccessWarning
                : device.managed
                  ? $.remoteDevices.managedHelp
                  : $.remoteDevices.serviceHelp;
            })}
          </p>
        )}
        {result.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {t(($) => {
              return result.error instanceof ApiError &&
                result.error.code === "REVOCATION_PENDING"
                ? $.remoteDevices.revocationPending
                : $.remoteDevices.saveFailed;
            })}
          </p>
        )}
      </DialogBody>
      {selectFolder && (
        <DialogFooter>
          <DialogClose render={<Button variant="outline" />}>
            {t(($) => {
              return $.chat.workspace.back;
            })}
          </DialogClose>
          <DialogClose
            render={
              <Button
                disabled={pending || !deviceAccessAllowed(device, now(), "fs")}
                onClick={selectFolder}
              />
            }
          >
            {t(($) => {
              return $.projects.selectFolder;
            })}
          </DialogClose>
        </DialogFooter>
      )}
    </DialogContent>
  );
}

export function ServicePermissionButton({
  device,
  summary,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly summary: string;
}) {
  const { t } = useTranslation();
  return (
    <Dialog>
      <TooltipProvider delay={200}>
        <Tooltip>
          <TooltipTrigger
            render={
              <DialogTrigger
                render={
                  <Button
                    variant="quiet"
                    size="icon-xs"
                    disabled={!device.services?.length}
                    aria-label={t(
                      ($) => {
                        return $.connectors.card.managePermissionsFor;
                      },
                      { connector: device.displayName },
                    )}
                    aria-description={summary}
                  />
                }
              >
                <SlidersHorizontal size={15} aria-hidden />
              </DialogTrigger>
            }
          />
          <TooltipContent side="top">
            {t(($) => {
              return $.connectors.card.managePermissions;
            })}
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
      <ServiceDialogContent device={device} />
    </Dialog>
  );
}

export function ServicePolicyControl({
  device,
  fullWidth,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly fullWidth: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            variant="outline"
            size="sm"
            className={
              fullWidth
                ? undefined
                : "h-auto min-h-8 px-2 py-1 text-xs whitespace-normal wrap-anywhere"
            }
            disabled={!device.services?.length}
          />
        }
      >
        {t(($) => {
          return device.ownerAccess || device.unifiedAccess
            ? $.remoteDevices.agentAccess
            : $.connectors.card.managePermissions;
        })}
      </DialogTrigger>
      <ServiceDialogContent device={device} />
    </Dialog>
  );
}
