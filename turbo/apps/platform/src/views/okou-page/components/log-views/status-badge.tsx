import {
  CircleCheck,
  Clock,
  Play,
  CircleX,
  ClockAlert,
  Ban,
} from "lucide-react";
import { Badge } from "@okouai/ui";
import type { LogStatus } from "../../../../signals/okou-page/log-types.ts";
import { i18n } from "../../../../i18n/index.ts";

interface StatusBadgeConfig {
  icon: typeof CircleCheck;
  iconClassName: string;
}

const statusIcons = Object.freeze({
  queued: {
    icon: Clock,
    iconClassName: "text-gray-400",
  },
  pending: {
    icon: Clock,
    iconClassName: "text-yellow-600",
  },
  running: {
    icon: Play,
    iconClassName: "text-sky-600",
  },
  completed: {
    icon: CircleCheck,
    iconClassName: "text-green-600",
  },
  failed: {
    icon: CircleX,
    iconClassName: "text-red-600",
  },
  timeout: {
    icon: ClockAlert,
    iconClassName: "text-orange-600",
  },
  cancelled: {
    icon: Ban,
    iconClassName: "text-gray-600",
  },
} satisfies Record<LogStatus, StatusBadgeConfig>);

export function StatusBadge({ status }: { status: LogStatus }) {
  const { icon: Icon, iconClassName } = statusIcons[status];
  return (
    <Badge
      data-testid="status-badge"
      data-status={status}
      className="text-xs font-medium text-muted-foreground"
    >
      <Icon className={`h-3 w-3 ${iconClassName}`} />
      {i18n.t(($) => {
        return $.activity.statuses[status];
      })}
    </Badge>
  );
}
