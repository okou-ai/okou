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
} from "@okouai/ui";
import { SlidersHorizontal } from "lucide-react";
import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";

import { now } from "../../lib/time.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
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
export function serviceSummary(
  services: RemoteServicePolicy[],
  time: number,
  unified?: boolean,
) {
  const policy = services[0];
  if (unified && policy) {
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
  unified,
  pending,
  change,
}: {
  readonly policy: RemoteServicePolicy;
  readonly unified: boolean;
  readonly pending: boolean;
  readonly change: (body: RemoteServiceChange) => void;
}) {
  const { t } = useTranslation();
  const { expiresAt } = policy;
  const service = unified ? "mac" : policy.service;
  const label = unified
    ? t(($) => {
        return $.remoteDevices.agentAccess;
      })
    : serviceLabel(policy.service);
  const action = currentServiceAction(policy, now());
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
}: {
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  const [result, save] = useLoadableSet(updateRemoteDeviceAccess$);
  return (
    <DialogContent maxWidth="lg">
      <DialogHeader>
        <DialogTitle>{device.displayName}</DialogTitle>
        <DialogDescription>
          {t(($) => {
            return device.unifiedAccess
              ? $.remoteDevices.macAccessScope
              : $.remoteDevices.accessScope;
          })}
        </DialogDescription>
      </DialogHeader>
      <DialogBody>
        <div className="divide-y divide-divider">
          {(device.unifiedAccess
            ? device.services?.slice(0, 1)
            : device.services
          )?.map((policy) => {
            return (
              <ServiceRow
                key={policy.service}
                policy={policy}
                unified={Boolean(device.unifiedAccess)}
                pending={pending}
                change={(body) => {
                  detach(save(device.id, body, signal), Reason.DomCallback);
                }}
              />
            );
          })}
        </div>
        {!device.unifiedAccess && (
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return device.managed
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
    </DialogContent>
  );
}

export function ServicePermissionButton({
  device,
  summary,
  showSummary,
}: {
  readonly showSummary?: boolean;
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
                    size={showSummary ? "sm" : "icon-xs"}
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
                {showSummary && (
                  <span className="hidden text-xs @sm:inline">{summary}</span>
                )}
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
