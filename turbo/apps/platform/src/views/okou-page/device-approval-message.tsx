import type { DeviceReceipt } from "@okouai/api-contracts/validators/chat-action-input";
import { useLoadable } from "ccstate-react";
import { i18n } from "../../i18n/index.ts";
import { ShieldCheck, ShieldOff } from "lucide-react";
import { useTranslation } from "react-i18next";
import { remoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { computerDurationLabel } from "../computer-access-duration.ts";
import { ChatUserMessageBubble } from "./chat-message-surface.tsx";

export interface DeviceApprovalSummary {
  label: string;
  duration?: string;
}

function approvalLabel(results: DeviceReceipt["results"], device: string) {
  if (results.length > 1) {
    return i18n.t(
      ($) => {
        return $.chat.approval.deviceBoth;
      },
      { device },
    );
  }
  if (results[0]?.service === "network") {
    return i18n.t(
      ($) => {
        return $.chat.approval.deviceNetwork;
      },
      { device },
    );
  }
  return i18n.t(
    ($) => {
      return $.chat.approval.deviceControl;
    },
    { device },
  );
}

export function useDeviceApprovalSummary({
  results,
  duration,
}: DeviceReceipt): DeviceApprovalSummary {
  const { t } = useTranslation();
  const directory = useLoadable(remoteDeviceDirectory$);
  // One device can grant both Control and Network. Availability is per device.
  const targets = new Map(
    results.map(({ deviceId, status }) => {
      return [deviceId, status];
    }),
  );
  const granted = [...targets.values()].filter((status) => {
    return status === "granted";
  }).length;
  const total = targets.size;
  if (!granted) {
    return {
      label: t(($) => {
        return $.chat.approval.devicesOffline;
      }),
    };
  }
  const period =
    duration === "always"
      ? t(($) => {
          return $.authorization.permission.durationOptions.always;
        })
      : computerDurationLabel(duration);
  if (total > 1) {
    const label =
      granted === total
        ? t(
            ($) => {
              return $.chat.approval.devicesAllowed;
            },
            { total },
          )
        : t(
            ($) => {
              return $.chat.approval.devicesPartial;
            },
            { granted, total },
          );
    return { label, duration: period };
  }
  // Receipts store IDs. A removed device must not expose a raw identifier.
  const device =
    directory.state === "hasData"
      ? directory.data.find((item) => {
          return item.id === results[0]?.deviceId;
        })
      : undefined;
  const name =
    device?.displayName ??
    t(($) => {
      return $.chat.approval.device;
    });
  return { label: approvalLabel(results, name), duration: period };
}

export function DeviceApprovalMessage({
  label,
  duration,
}: DeviceApprovalSummary) {
  const Icon = duration ? ShieldCheck : ShieldOff;
  return (
    <ChatUserMessageBubble className="flex items-start gap-2 px-4 py-3">
      <Icon
        aria-hidden
        className="mt-1 size-4 shrink-0 text-muted-foreground"
      />
      <span className="min-w-0">
        {label}
        {duration && (
          <span className="whitespace-nowrap text-sm text-muted-foreground">
            {" · "}
            {duration}
          </span>
        )}
      </span>
    </ChatUserMessageBubble>
  );
}
