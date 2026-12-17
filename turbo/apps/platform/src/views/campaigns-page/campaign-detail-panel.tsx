import type {
  CampaignDetail,
  CampaignStatus,
  ListCampaignSenderConnectorsResponse,
} from "@okouai/api-contracts/contracts/campaign";
import {
  Badge,
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  buttonVariants,
  cn,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { MessageSquare, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  deleteCampaign$,
  saveCampaignEmailStrategy$,
  selectedCampaignTab$,
  setCampaignDetailTab$,
  updateCampaign$,
  type CampaignDetailTab,
} from "../../signals/campaigns/campaigns-page.ts";
import {
  campaignPageStrategyEditor,
  deleteCampaignConfirmOpen$,
  setDeleteCampaignConfirmOpen$,
} from "../../signals/campaigns/campaigns-page-ui.ts";
import {
  strategyToDraft,
  type EmailStrategyDraft,
} from "../../signals/campaigns/email-strategy-editor-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import {
  ALLOWED_CAMPAIGN_STATUS_TRANSITIONS,
  CampaignStatusBadge,
  useCampaignStatusLabel,
} from "./campaign-badges.tsx";
import { CampaignContactsTab } from "./campaign-contacts-tab.tsx";
import { CampaignEmailsTab } from "./campaign-emails-tab.tsx";
import { EmailStrategyEditor } from "./email-strategy-editor.tsx";

function fallbackStrategyDraft(
  defaultLabel: string,
  defaultSubject: string,
  defaultBody: string,
  defaultConnectorId: string | null,
): EmailStrategyDraft {
  return {
    strategy: "direct",
    followUpDays: [3, 7],
    senderConnectorId: defaultConnectorId,
    templates: [
      {
        key: "direct",
        label: defaultLabel,
        recommended: true,
        subject: defaultSubject,
        body: defaultBody,
      },
    ],
  };
}

function CampaignMetricsRow({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const items = [
    {
      label: t(($) => {
        return $.campaigns.metrics.contactsHeading;
      }),
      value: campaign.counts.totalContacts,
    },
    {
      label: t(($) => {
        return $.campaigns.metrics.readyHeading;
      }),
      value: campaign.counts.readyContacts,
    },
    {
      label: t(($) => {
        return $.campaigns.metrics.contactedHeading;
      }),
      value: campaign.counts.contactedContacts,
    },
    {
      label: t(($) => {
        return $.campaigns.metrics.repliedHeading;
      }),
      value: campaign.counts.repliedContacts,
    },
    {
      label: t(($) => {
        return $.campaigns.metrics.meetingsHeading;
      }),
      value: campaign.counts.meetingContacts,
    },
  ];
  return (
    <div className="grid grid-cols-2 gap-2 border-t border-border pt-3 sm:grid-cols-5">
      {items.map((item) => {
        return (
          <div key={item.label} className="flex flex-col">
            <span className="text-xs text-muted-foreground">{item.label}</span>
            <span className="text-base font-semibold text-foreground">
              {item.value}
            </span>
          </div>
        );
      })}
    </div>
  );
}

function CampaignDetailHeader({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const [updateLoadable, updateCampaign] = useLoadableSet(updateCampaign$);
  const setDeleteOpen = useSet(setDeleteCampaignConfirmOpen$);
  const pageSignal = useGet(pageSignal$);
  const statusLabel = useCampaignStatusLabel();
  const nextStatuses = ALLOWED_CAMPAIGN_STATUS_TRANSITIONS[campaign.status];
  const mutating = updateLoadable?.state === "loading";

  const handleTransition = (status: CampaignStatus) => {
    detach(
      updateCampaign(campaign.id, { status }, pageSignal),
      Reason.DomCallback,
      "transition campaign status",
    );
  };

  return (
    <div className="flex flex-col gap-3 rounded-2xl border border-border bg-card p-5">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2.5">
          <h2 className="truncate text-lg font-semibold text-foreground">
            {campaign.title}
          </h2>
          <CampaignStatusBadge status={campaign.status} />
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {nextStatuses.map((status) => {
            return (
              <Button
                key={status}
                type="button"
                size="sm"
                variant={status === "running" ? "default" : "outline"}
                disabled={mutating}
                onClick={() => {
                  handleTransition(status);
                }}
              >
                {t(
                  ($) => {
                    return $.campaigns.actions.transitionTo;
                  },
                  { status: statusLabel(status) },
                )}
              </Button>
            );
          })}
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={mutating}
            aria-label={t(($) => {
              return $.campaigns.actions.deleteCampaign;
            })}
            onClick={() => {
              setDeleteOpen(true);
            }}
          >
            <Trash2 className="size-4" />
          </Button>
        </div>
      </div>

      {campaign.persona && campaign.persona.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {campaign.persona.map((field) => {
            return (
              <Badge key={field.key} className="text-xs text-muted-foreground">
                <span className="font-medium text-foreground">
                  {field.label}:
                </span>
                <span>{field.value}</span>
              </Badge>
            );
          })}
        </div>
      )}

      {campaign.threadIds.length > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xs font-medium text-muted-foreground">
            {t(($) => {
              return $.campaigns.detail.linkedThreads;
            })}
          </span>
          {campaign.threadIds.map((threadId, index) => {
            return (
              <Link
                key={threadId}
                pathname={ROUTES.chat}
                options={{ pathParams: { threadId } }}
                className={cn(
                  buttonVariants({ variant: "outline", size: "sm" }),
                  "h-7 px-2.5 text-xs no-underline",
                )}
              >
                <MessageSquare className="size-3.5" />
                <span>
                  {t(
                    ($) => {
                      return $.campaigns.detail.threadLink;
                    },
                    { index: index + 1 },
                  )}
                </span>
              </Link>
            );
          })}
        </div>
      )}

      <CampaignMetricsRow campaign={campaign} />
    </div>
  );
}

function DeleteCampaignDialog({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const open = useGet(deleteCampaignConfirmOpen$);
  const setOpen = useSet(setDeleteCampaignConfirmOpen$);
  const [deleteLoadable, deleteCampaign] = useLoadableSet(deleteCampaign$);
  const pageSignal = useGet(pageSignal$);

  const handleDelete = () => {
    detach(
      (async () => {
        await deleteCampaign(campaign.id, pageSignal);
        setOpen(false);
      })(),
      Reason.DomCallback,
      "delete campaign",
    );
  };

  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogContent maxWidth="md">
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.campaigns.deleteDialog.title;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(
              ($) => {
                return $.campaigns.deleteDialog.description;
              },
              { title: campaign.title },
            )}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button
            type="button"
            variant="outline"
            onClick={() => {
              setOpen(false);
            }}
          >
            {t(($) => {
              return $.campaigns.actions.cancel;
            })}
          </Button>
          <Button
            type="button"
            variant="destructive"
            disabled={deleteLoadable?.state === "loading"}
            onClick={handleDelete}
          >
            {t(($) => {
              return $.campaigns.actions.deleteConfirm;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function CampaignDetailPanel({
  campaign,
  connectorsData,
}: {
  readonly campaign: CampaignDetail;
  readonly connectorsData: ListCampaignSenderConnectorsResponse;
}) {
  const { t } = useTranslation();
  const activeTab = useGet(selectedCampaignTab$);
  const setDetailTab = useSet(setCampaignDetailTab$);
  const [saveLoadable, saveStrategy] = useLoadableSet(
    saveCampaignEmailStrategy$,
  );
  const pageSignal = useGet(pageSignal$);

  const strategyDraft = campaign.emailStrategy
    ? strategyToDraft(campaign.emailStrategy, connectorsData.defaultConnectorId)
    : fallbackStrategyDraft(
        t(($) => {
          return $.campaigns.strategy.defaultTemplateLabel;
        }),
        t(($) => {
          return $.campaigns.strategy.defaultTemplateSubject;
        }),
        t(($) => {
          return $.campaigns.strategy.defaultTemplateBody;
        }),
        connectorsData.defaultConnectorId,
      );

  return (
    <div className="flex flex-col gap-5">
      <CampaignDetailHeader campaign={campaign} />

      <Tabs
        value={activeTab}
        onValueChange={(value) => {
          if (
            value === "contacts" ||
            value === "emails" ||
            value === "strategy"
          ) {
            setDetailTab(value as CampaignDetailTab);
          }
        }}
        className="flex flex-col gap-4"
      >
        <TabsList>
          <TabsTrigger value="contacts">
            {t(($) => {
              return $.campaigns.tabs.contacts;
            })}{" "}
            ({campaign.contacts.length})
          </TabsTrigger>
          <TabsTrigger value="emails">
            {t(($) => {
              return $.campaigns.tabs.emails;
            })}{" "}
            ({campaign.emails.length})
          </TabsTrigger>
          <TabsTrigger value="strategy">
            {t(($) => {
              return $.campaigns.tabs.strategy;
            })}
          </TabsTrigger>
        </TabsList>

        <TabsContent value="contacts">
          <CampaignContactsTab campaign={campaign} />
        </TabsContent>

        <TabsContent value="emails">
          <CampaignEmailsTab campaign={campaign} />
        </TabsContent>

        <TabsContent value="strategy">
          <div className="rounded-2xl border border-border bg-card p-5">
            <EmailStrategyEditor
              syncKey={`${campaign.id}-${campaign.emailStrategy?.id ?? "none"}-${campaign.emailStrategy?.updatedAt ?? "0"}`}
              signals={campaignPageStrategyEditor}
              initialStrategy={strategyDraft}
              connectors={connectorsData.connectors}
              defaultConnectorId={connectorsData.defaultConnectorId}
              saving={saveLoadable?.state === "loading"}
              onSave={async (input) => {
                await saveStrategy(
                  campaign.id,
                  campaign.emailStrategyId,
                  input,
                  pageSignal,
                );
              }}
            />
          </div>
        </TabsContent>
      </Tabs>

      <DeleteCampaignDialog campaign={campaign} />
    </div>
  );
}
