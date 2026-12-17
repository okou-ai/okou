import type {
  CampaignDetail,
  CampaignStatus,
} from "@okouai/api-contracts/contracts/campaign";
import { Badge, Button, Skeleton, buttonVariants, cn } from "@okouai/ui";
import { useGet, useLastLoadable, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowUpRight, Users } from "lucide-react";
import { useTranslation } from "react-i18next";

import { peopleCampaignEnabled$ } from "../../signals/campaigns/people-campaign-enabled.ts";
import type { CampaignShortlistCardSignals } from "../../signals/chat-page/campaign-card-blocks.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatCard } from "../okou-page/components/chat-card.tsx";
import { Link } from "../router/link.tsx";
import {
  ALLOWED_CAMPAIGN_STATUS_TRANSITIONS,
  CampaignStatusBadge,
  ContactStatusBadge,
  formatContactProfileValue,
  useCampaignStatusLabel,
} from "./campaign-badges.tsx";

const PREVIEW_CONTACT_LIMIT = 5;

function ShortlistHeader({ campaign }: { readonly campaign: CampaignDetail }) {
  const { t } = useTranslation();
  return (
    <>
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="flex min-w-0 flex-1 items-center gap-2">
          <Users className="size-4 shrink-0 text-brand-text" />
          <span className="truncate font-semibold text-foreground">
            {campaign.title}
          </span>
          <CampaignStatusBadge status={campaign.status} />
        </div>
        <Link
          pathname={ROUTES.campaigns}
          options={{
            searchParams: new URLSearchParams({ campaign: campaign.id }),
          }}
          className={cn(
            buttonVariants({ variant: "outline", size: "sm" }),
            "no-underline",
          )}
        >
          <span>
            {t(($) => {
              return $.campaigns.shortlist.openCampaign;
            })}
          </span>
          <ArrowUpRight className="size-3.5" />
        </Link>
      </div>

      {campaign.persona && campaign.persona.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {campaign.persona.map((item) => {
            return (
              <Badge key={item.key} className="text-xs text-muted-foreground">
                <span className="font-medium text-foreground">
                  {item.label}:
                </span>
                <span>{item.value}</span>
              </Badge>
            );
          })}
        </div>
      )}

      <div className="flex flex-wrap gap-3 text-xs text-muted-foreground">
        <span>
          {t(
            ($) => {
              return $.campaigns.metrics.totalContacts;
            },
            { count: campaign.counts.totalContacts },
          )}
        </span>
        <span>
          {t(
            ($) => {
              return $.campaigns.metrics.contacted;
            },
            { count: campaign.counts.contactedContacts },
          )}
        </span>
        <span>
          {t(
            ($) => {
              return $.campaigns.metrics.replied;
            },
            { count: campaign.counts.repliedContacts },
          )}
        </span>
      </div>
    </>
  );
}

function ShortlistContactsPreview({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const previewContacts = campaign.contacts.slice(0, PREVIEW_CONTACT_LIMIT);

  if (previewContacts.length === 0) {
    return (
      <p className="text-xs text-muted-foreground">
        {t(($) => {
          return $.campaigns.shortlist.emptyContacts;
        })}
      </p>
    );
  }

  return (
    <>
      <div className="flex flex-col divide-y divide-border rounded-lg border border-border">
        {previewContacts.map((contact) => {
          return (
            <div
              key={contact.id}
              className="flex items-center justify-between gap-2 px-3 py-2 text-sm"
            >
              <div className="min-w-0 flex-1">
                <div className="flex items-center gap-2">
                  <span className="truncate font-medium text-foreground">
                    {contact.name}
                  </span>
                  {contact.email && (
                    <span className="truncate text-xs text-muted-foreground">
                      {contact.email}
                    </span>
                  )}
                </div>
                {contact.profile.length > 0 && (
                  <div className="mt-0.5 flex flex-wrap gap-2 text-xs text-muted-foreground">
                    {contact.profile.slice(0, 2).map((field) => {
                      return (
                        <span key={field.key}>
                          {field.label}:{" "}
                          {formatContactProfileValue(field.value)}
                        </span>
                      );
                    })}
                  </div>
                )}
              </div>
              <ContactStatusBadge status={contact.status} />
            </div>
          );
        })}
      </div>
      {campaign.contacts.length > PREVIEW_CONTACT_LIMIT && (
        <p className="text-xs text-muted-foreground">
          {t(
            ($) => {
              return $.campaigns.shortlist.moreContacts;
            },
            { count: campaign.contacts.length - PREVIEW_CONTACT_LIMIT },
          )}
        </p>
      )}
    </>
  );
}

export function CampaignShortlistCard({
  signals,
}: {
  readonly signals: CampaignShortlistCardSignals;
}) {
  const { t } = useTranslation();
  const enabled = useLastResolved(peopleCampaignEnabled$);
  const loadable = useLastLoadable(signals.campaign$);
  const [statusLoadable, updateStatus] = useLoadableSet(signals.updateStatus$);
  const pageSignal = useGet(pageSignal$);
  const statusLabel = useCampaignStatusLabel();

  if (enabled === false) {
    return (
      <a
        href={signals.href}
        className="text-link hover:text-link-hover hover:underline"
      >
        {signals.originalUrl}
      </a>
    );
  }

  if (enabled === undefined || loadable.state === "loading") {
    return (
      <ChatCard
        data-testid="campaign-shortlist-card-loading"
        className="w-full max-w-xl p-4"
      >
        <div className="flex flex-col gap-3">
          <Skeleton className="h-5 w-1/2 rounded" />
          <Skeleton className="h-4 w-3/4 rounded" />
          <Skeleton className="h-16 w-full rounded" />
        </div>
      </ChatCard>
    );
  }

  if (loadable.state === "hasError" || loadable.data === null) {
    return (
      <ChatCard
        data-testid="campaign-shortlist-card-unavailable"
        className="w-full max-w-xl p-4 text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.campaigns.shortlist.unavailable;
        })}
      </ChatCard>
    );
  }

  const campaign = loadable.data;
  const nextStatuses = ALLOWED_CAMPAIGN_STATUS_TRANSITIONS[campaign.status];
  const updatingStatus = statusLoadable?.state === "loading";

  const handleStatusChange = (status: CampaignStatus) => {
    detach(
      updateStatus(status, pageSignal),
      Reason.DomCallback,
      "update campaign shortlist status",
    );
  };

  return (
    <ChatCard
      data-testid="campaign-shortlist-card"
      className="flex w-full max-w-xl flex-col gap-3 p-4"
    >
      <ShortlistHeader campaign={campaign} />
      <ShortlistContactsPreview campaign={campaign} />
      {nextStatuses.length > 0 && (
        <div className="flex flex-wrap justify-end gap-2">
          {nextStatuses.map((nextStatus) => {
            return (
              <Button
                key={nextStatus}
                type="button"
                size="sm"
                variant={nextStatus === "running" ? "default" : "outline"}
                disabled={updatingStatus}
                onClick={() => {
                  handleStatusChange(nextStatus);
                }}
              >
                {t(
                  ($) => {
                    return $.campaigns.actions.transitionTo;
                  },
                  { status: statusLabel(nextStatus) },
                )}
              </Button>
            );
          })}
        </div>
      )}
    </ChatCard>
  );
}
