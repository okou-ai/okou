import type {
  CampaignContactProfileField,
  CampaignContactStatus,
  CampaignEmailDeliveryState,
  CampaignStatus,
} from "@okouai/api-contracts/contracts/campaign";
import { Badge, cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

export const CAMPAIGN_STATUSES: readonly CampaignStatus[] = [
  "sourcing",
  "draft",
  "running",
  "paused",
  "completed",
];

export const CAMPAIGN_CONTACT_STATUSES: readonly CampaignContactStatus[] = [
  "ready",
  "contacted",
  "replied",
  "meeting",
  "on_hold",
  "paused",
  "closed",
];

export const ALLOWED_CAMPAIGN_STATUS_TRANSITIONS: Readonly<
  Record<CampaignStatus, readonly CampaignStatus[]>
> = {
  sourcing: ["draft"],
  draft: ["running"],
  running: ["paused", "completed"],
  paused: ["running", "completed"],
  completed: [],
};

const CAMPAIGN_STATUS_CLASS: Readonly<Record<CampaignStatus, string>> = {
  sourcing: "border-border bg-muted text-muted-foreground",
  draft: "border-border bg-secondary text-secondary-foreground",
  running: "border-primary/40 bg-brand-subtle text-brand-text",
  paused: "border-border bg-muted text-foreground",
  completed: "border-border bg-secondary text-foreground",
};

const CONTACT_STATUS_CLASS: Readonly<Record<CampaignContactStatus, string>> = {
  ready: "border-border bg-secondary text-secondary-foreground",
  contacted: "border-primary/40 bg-brand-subtle text-brand-text",
  replied: "border-primary/50 bg-brand-subtle text-brand-text font-medium",
  meeting: "border-primary bg-primary/15 text-brand-text font-medium",
  on_hold: "border-border bg-muted text-muted-foreground",
  paused: "border-border bg-muted text-muted-foreground",
  closed: "border-border bg-muted text-muted-foreground",
};

const EMAIL_STATE_CLASS: Readonly<Record<CampaignEmailDeliveryState, string>> =
  {
    draft: "border-border bg-secondary text-secondary-foreground",
    queued: "border-border bg-muted text-foreground",
    sent: "border-primary/40 bg-brand-subtle text-brand-text",
    replied: "border-primary bg-primary/15 text-brand-text font-medium",
    skipped: "border-border bg-muted text-muted-foreground line-through",
  };

export function useCampaignStatusLabel(): (status: CampaignStatus) => string {
  const { t } = useTranslation();
  return (status: CampaignStatus) => {
    switch (status) {
      case "sourcing": {
        return t(($) => {
          return $.campaigns.status.sourcing;
        });
      }
      case "draft": {
        return t(($) => {
          return $.campaigns.status.draft;
        });
      }
      case "running": {
        return t(($) => {
          return $.campaigns.status.running;
        });
      }
      case "paused": {
        return t(($) => {
          return $.campaigns.status.paused;
        });
      }
      case "completed": {
        return t(($) => {
          return $.campaigns.status.completed;
        });
      }
    }
  };
}

export function useContactStatusLabel(): (
  status: CampaignContactStatus,
) => string {
  const { t } = useTranslation();
  return (status: CampaignContactStatus) => {
    switch (status) {
      case "ready": {
        return t(($) => {
          return $.campaigns.contactStatus.ready;
        });
      }
      case "contacted": {
        return t(($) => {
          return $.campaigns.contactStatus.contacted;
        });
      }
      case "replied": {
        return t(($) => {
          return $.campaigns.contactStatus.replied;
        });
      }
      case "meeting": {
        return t(($) => {
          return $.campaigns.contactStatus.meeting;
        });
      }
      case "on_hold": {
        return t(($) => {
          return $.campaigns.contactStatus.onHold;
        });
      }
      case "paused": {
        return t(($) => {
          return $.campaigns.contactStatus.paused;
        });
      }
      case "closed": {
        return t(($) => {
          return $.campaigns.contactStatus.closed;
        });
      }
    }
  };
}

export function useEmailDeliveryStateLabel(): (
  state: CampaignEmailDeliveryState,
) => string {
  const { t } = useTranslation();
  return (state: CampaignEmailDeliveryState) => {
    switch (state) {
      case "draft": {
        return t(($) => {
          return $.campaigns.emailState.draft;
        });
      }
      case "queued": {
        return t(($) => {
          return $.campaigns.emailState.queued;
        });
      }
      case "sent": {
        return t(($) => {
          return $.campaigns.emailState.sent;
        });
      }
      case "replied": {
        return t(($) => {
          return $.campaigns.emailState.replied;
        });
      }
      case "skipped": {
        return t(($) => {
          return $.campaigns.emailState.skipped;
        });
      }
    }
  };
}

export function CampaignStatusBadge({
  status,
  className,
}: {
  readonly status: CampaignStatus;
  readonly className?: string;
}) {
  const label = useCampaignStatusLabel()(status);
  return (
    <Badge
      className={cn(
        "text-xs font-medium",
        CAMPAIGN_STATUS_CLASS[status],
        className,
      )}
    >
      {label}
    </Badge>
  );
}

export function ContactStatusBadge({
  status,
  className,
}: {
  readonly status: CampaignContactStatus;
  readonly className?: string;
}) {
  const label = useContactStatusLabel()(status);
  return (
    <Badge
      className={cn(
        "text-xs font-medium",
        CONTACT_STATUS_CLASS[status],
        className,
      )}
    >
      {label}
    </Badge>
  );
}

export function EmailDeliveryStateBadge({
  state,
  className,
}: {
  readonly state: CampaignEmailDeliveryState;
  readonly className?: string;
}) {
  const label = useEmailDeliveryStateLabel()(state);
  return (
    <Badge
      className={cn("text-xs font-medium", EMAIL_STATE_CLASS[state], className)}
    >
      {label}
    </Badge>
  );
}

export function formatContactProfileValue(
  value: CampaignContactProfileField["value"],
): string {
  if (Array.isArray(value)) {
    return value.join(", ");
  }
  return String(value);
}
