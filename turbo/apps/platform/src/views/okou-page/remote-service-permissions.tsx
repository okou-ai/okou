import { computerAccessDurationSchema } from "@okouai/api-contracts/validators/computer-access";
import { computerDurationLabel } from "../computer-access-duration.ts";
import { ApiError } from "../../lib/api-error.ts";
import type {
  RemoteDeviceDirectoryItem,
  RemoteServicePolicy,
  RemoteServiceChange,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
  PopoverItem,
  PopoverClose,
  Tooltip,
  TooltipProvider,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { Check, ChevronDown, SlidersHorizontal } from "lucide-react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { now } from "../../lib/time.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  controlPolicy,
  deviceAccessAllowed,
  remoteDeviceAccessPending$,
  updateRemoteDeviceAccess$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  permissionDurationLabel,
  allowDurationMenuLabel,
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

export function serviceGroupLabel(service: "control" | "forward") {
  return i18n.t(($) => {
    return service === "forward"
      ? $.remoteDevices.usage.network
      : $.remoteDevices.serviceControl;
  });
}

export function serviceSummary(services: RemoteServicePolicy[], time: number) {
  const policy = controlPolicy(services, time);
  if (!policy) {
    return i18n.t(($) => {
      return $.remoteDevices.off;
    });
  }
  const { action } = policy;
  if (action === "partial") {
    return i18n.t(($) => {
      return $.remoteDevices.accessStillActive;
    });
  }
  if (action === "allow") {
    return policy.expiresAt
      ? permissionDurationLabel({
          expiresAt: policy.expiresAt,
          selected: undefined,
        })
      : i18n.t(($) => {
          return $.remoteDevices.alwaysAllowed;
        });
  }
  return i18n.t(($) => {
    return action === "deny" ? $.remoteDevices.blocked : $.remoteDevices.ask;
  });
}

type DeviceProps = { readonly device: RemoteDeviceDirectoryItem };

export function ServiceChoices({
  device,
  inline,
}: DeviceProps & { readonly inline?: boolean }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  const save = useSet(updateRemoteDeviceAccess$);
  const time = now();
  const policy = controlPolicy(device.services ?? [], time);
  if (!policy) {
    return null;
  }
  const { action } = policy;
  const service = device.unifiedAccess ? "mac" : "control";
  async function change(body: RemoteServiceChange) {
    const [outcome] = await Promise.allSettled([save(device.id, body, signal)]);
    if (outcome.status === "rejected" && !signal.aborted) {
      const error: unknown = outcome.reason;
      toast.error(
        t(($) => {
          return error instanceof ApiError &&
            error.code === "REVOCATION_PENDING"
            ? $.remoteDevices.revocationPending
            : $.remoteDevices.saveFailed;
        }),
      );
    }
  }
  const durations = computerAccessDurationSchema.options.filter((option) => {
    return (
      device.accessDurations?.includes(option) ??
      (option !== "14d" && option !== "30d")
    );
  });
  const choices = ["ask", ...durations, "deny"] as const;
  return (
    <>
      {device.unifiedAccess && (
        <p className="px-2 py-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.macAccessScope;
          })}
        </p>
      )}
      {choices.map((value) => {
        const selected =
          value === "always"
            ? action === "allow" && !policy.expiresAt
            : value === action;
        const text =
          value === "ask"
            ? t(($) => {
                return action === "allow" || action === "partial"
                  ? $.remoteDevices.stopAndAsk
                  : $.remoteDevices.ask;
              })
            : value === "deny"
              ? t(($) => {
                  return $.remoteDevices.blockAccess;
                })
              : value === "14d" || value === "30d"
                ? t(
                    ($) => {
                      return $.remoteDevices.allowDuration;
                    },
                    { duration: computerDurationLabel(value) },
                  )
                : allowDurationMenuLabel(value);
        const label = (
          <>
            {text}
            {selected && <Check className="ml-auto" size={16} aria-hidden />}
          </>
        );
        const className =
          value === "deny"
            ? "mt-1 border-t border-divider text-destructive"
            : undefined;
        function select() {
          const body: RemoteServiceChange =
            value === "ask" || value === "deny"
              ? { service, action: value }
              : { service, action: "allow", expiresIn: value };
          detach(change(body), Reason.DomCallback);
        }
        return inline ? (
          <PopoverClose
            key={value}
            render={<PopoverItem className={className} />}
            disabled={pending}
            onClick={select}
          >
            {label}
          </PopoverClose>
        ) : (
          <DropdownMenuItem
            key={value}
            disabled={pending}
            className={className}
            onClick={select}
          >
            {label}
          </DropdownMenuItem>
        );
      })}
      {/* Control changes leave TCP forwarding untouched, so an active Network
      grant needs its own stop. The legacy Mac target already covers it. */}
      {!device.unifiedAccess &&
        deviceAccessAllowed(device, time, "forward") && (
          <StopNetworkChoice
            inline={inline}
            disabled={pending}
            onSelect={() => {
              detach(
                change({ service: "forward", action: "ask" }),
                Reason.DomCallback,
              );
            }}
          />
        )}
    </>
  );
}

function StopNetworkChoice({
  inline,
  disabled,
  onSelect,
}: {
  readonly inline: boolean | undefined;
  readonly disabled: boolean;
  readonly onSelect: () => void;
}) {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.remoteDevices.stopNetworkAccess;
  });
  const className = "mt-1 border-t border-divider";
  return inline ? (
    <PopoverClose
      render={<PopoverItem className={className} />}
      disabled={disabled}
      onClick={onSelect}
    >
      {label}
    </PopoverClose>
  ) : (
    <DropdownMenuItem
      disabled={disabled}
      className={className}
      onClick={onSelect}
    >
      {label}
    </DropdownMenuItem>
  );
}

export function ServiceMenu({
  device,
  trigger,
}: DeviceProps & { readonly trigger: React.ReactElement }) {
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={trigger}
        disabled={!controlPolicy(device.services ?? [], now())}
      />
      <DropdownMenuContent align="end" className="w-64">
        <ServiceChoices device={device} />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

export function ServicePermissionButton({
  device,
  summary,
  size = "icon-xs",
}: DeviceProps & {
  readonly summary: string;
  // Computers rows match their 32px siblings; the composer keeps 28px.
  readonly size?: "icon-xs" | "icon-sm";
}) {
  const { t } = useTranslation();
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <ServiceMenu
          device={device}
          trigger={
            <TooltipTrigger
              render={
                <Button
                  variant="quiet"
                  size={size}
                  aria-label={t(
                    ($) => {
                      return $.connectors.card.managePermissionsFor;
                    },
                    { connector: device.displayName },
                  )}
                  aria-description={summary}
                >
                  <SlidersHorizontal
                    size={size === "icon-sm" ? 16 : 15}
                    aria-hidden
                  />
                </Button>
              }
            />
          }
        />
        <TooltipContent side="top">
          {t(($) => {
            return $.connectors.card.managePermissions;
          })}
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

export function ServicePolicyControl({
  device,
  fullWidth,
}: DeviceProps & { readonly fullWidth: boolean }) {
  return (
    <ServiceMenu
      device={device}
      trigger={
        <Button
          variant="outline"
          size="sm"
          className={
            fullWidth
              ? "justify-between"
              : "h-auto min-h-8 px-2 py-1 text-xs whitespace-normal wrap-anywhere"
          }
        >
          {serviceSummary(device.services ?? [], now())}
          <ChevronDown aria-hidden size={14} />
        </Button>
      }
    />
  );
}
