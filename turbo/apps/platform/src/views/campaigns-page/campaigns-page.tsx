import type {
  CampaignPersonaField,
  CampaignSummary,
} from "@okouai/api-contracts/contracts/campaign";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
  ToggleButton,
  cn,
  surfaceVariants,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Megaphone, Plus, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  campaignSenderConnectors$,
  campaignStatusFilter$,
  campaignsList$,
  createCampaign$,
  effectiveSelectedCampaignId$,
  selectCampaign$,
  selectedCampaignDetail$,
  setCampaignStatusFilter$,
  type CampaignStatusFilter,
} from "../../signals/campaigns/campaigns-page.ts";
import {
  addCreateCampaignPersonaRow$,
  createCampaignDialog$,
  removeCreateCampaignPersonaRow$,
  setCreateCampaignDialogOpen$,
  updateCreateCampaignDialog$,
  updateCreateCampaignPersonaRow$,
} from "../../signals/campaigns/campaigns-page-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  CAMPAIGN_STATUSES,
  CampaignStatusBadge,
  useCampaignStatusLabel,
} from "./campaign-badges.tsx";
import { CampaignDetailPanel } from "./campaign-detail-panel.tsx";

function slugifyPersonaKey(label: string, fallbackIndex: number): string {
  const normalized = label
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, "_")
    .replace(/^_+|_+$/gu, "");
  return normalized.length > 0
    ? normalized.slice(0, 80)
    : `persona_${fallbackIndex + 1}`;
}

function CreateCampaignFormFields() {
  const { t } = useTranslation();
  const dialog = useGet(createCampaignDialog$);
  const updateDialog = useSet(updateCreateCampaignDialog$);
  const addPersonaRow = useSet(addCreateCampaignPersonaRow$);
  const updatePersonaRow = useSet(updateCreateCampaignPersonaRow$);
  const removePersonaRow = useSet(removeCreateCampaignPersonaRow$);
  const statusLabel = useCampaignStatusLabel();

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-col gap-1">
        <label
          htmlFor="new-campaign-title"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.createDialog.titleLabel;
          })}
        </label>
        <Input
          id="new-campaign-title"
          value={dialog.title}
          placeholder={t(($) => {
            return $.campaigns.createDialog.titlePlaceholder;
          })}
          onChange={(event) => {
            updateDialog({ title: event.target.value });
          }}
        />
      </div>
      <div className="flex flex-col gap-1">
        <span className="text-xs font-medium text-foreground">
          {t(($) => {
            return $.campaigns.createDialog.initialStatusLabel;
          })}
        </span>
        <Select
          value={dialog.status}
          onValueChange={(value) => {
            if (value === "sourcing" || value === "draft") {
              updateDialog({ status: value });
            }
          }}
        >
          <SelectTrigger
            aria-label={t(($) => {
              return $.campaigns.createDialog.initialStatusLabel;
            })}
          >
            <SelectValue>{statusLabel(dialog.status)}</SelectValue>
          </SelectTrigger>
          <SelectContent>
            <SelectItem value="sourcing">{statusLabel("sourcing")}</SelectItem>
            <SelectItem value="draft">{statusLabel("draft")}</SelectItem>
          </SelectContent>
        </Select>
      </div>
      <div className="flex flex-col gap-2">
        <div className="flex items-center justify-between">
          <span className="text-xs font-medium text-foreground">
            {t(($) => {
              return $.campaigns.createDialog.personaLabel;
            })}
          </span>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={addPersonaRow}
          >
            <Plus className="size-3.5" />
            {t(($) => {
              return $.campaigns.createDialog.addPersonaField;
            })}
          </Button>
        </div>
        {dialog.personaRows.map((row) => {
          return (
            <div key={row.id} className="flex items-center gap-2">
              <Input
                value={row.label}
                placeholder={t(($) => {
                  return $.campaigns.createDialog.personaKeyPlaceholder;
                })}
                onChange={(event) => {
                  updatePersonaRow(row.id, { label: event.target.value });
                }}
              />
              <Input
                value={row.value}
                placeholder={t(($) => {
                  return $.campaigns.createDialog.personaValuePlaceholder;
                })}
                onChange={(event) => {
                  updatePersonaRow(row.id, { value: event.target.value });
                }}
              />
              <Button
                type="button"
                variant="quiet"
                size="icon-sm"
                aria-label={t(($) => {
                  return $.campaigns.createDialog.removePersonaField;
                })}
                onClick={() => {
                  removePersonaRow(row.id);
                }}
              >
                <X className="size-4" />
              </Button>
            </div>
          );
        })}
      </div>
    </div>
  );
}

function CreateCampaignDialog() {
  const { t } = useTranslation();
  const dialog = useGet(createCampaignDialog$);
  const setOpen = useSet(setCreateCampaignDialogOpen$);
  const [createLoadable, createCampaign] = useLoadableSet(createCampaign$);
  const pageSignal = useGet(pageSignal$);

  const handleSubmit = () => {
    const trimmedTitle = dialog.title.trim();
    if (!trimmedTitle) {
      return;
    }
    const persona: CampaignPersonaField[] = [];
    for (const [index, row] of dialog.personaRows.entries()) {
      const label = row.label.trim();
      const value = row.value.trim();
      if (label && value) {
        persona.push({ key: slugifyPersonaKey(label, index), label, value });
      }
    }
    detach(
      (async () => {
        await createCampaign(
          {
            title: trimmedTitle,
            status: dialog.status,
            persona: persona.length > 0 ? persona : null,
          },
          pageSignal,
        );
        setOpen(false);
      })(),
      Reason.DomCallback,
      "create campaign",
    );
  };

  return (
    <Dialog open={dialog.open} onOpenChange={setOpen}>
      <DialogContent maxWidth="lg">
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.campaigns.createDialog.title;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.campaigns.createDialog.description;
            })}
          </DialogDescription>
        </DialogHeader>
        <CreateCampaignFormFields />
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
            disabled={
              createLoadable?.state === "loading" ||
              dialog.title.trim().length === 0
            }
            onClick={handleSubmit}
          >
            {t(($) => {
              return $.campaigns.createDialog.confirm;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function CampaignListSidebar({
  campaigns,
  selectedId,
}: {
  readonly campaigns: readonly CampaignSummary[];
  readonly selectedId: string | null;
}) {
  const { t } = useTranslation();
  const selectCampaign = useSet(selectCampaign$);

  return (
    <div data-testid="campaigns-list" className="flex flex-col gap-2.5">
      {campaigns.map((campaign) => {
        const isSelected = campaign.id === selectedId;
        return (
          <button
            key={campaign.id}
            type="button"
            aria-pressed={isSelected}
            onClick={() => {
              selectCampaign(campaign.id);
            }}
            className={cn(
              surfaceVariants({ radius: "compact", interactive: true }),
              "flex flex-col gap-2 p-4 text-left outline-none focus-visible:ring-2 focus-visible:ring-ring",
              isSelected && "border-primary",
            )}
          >
            <div className="flex items-start justify-between gap-2">
              <span className="line-clamp-2 text-sm font-semibold text-foreground">
                {campaign.title}
              </span>
              <CampaignStatusBadge status={campaign.status} />
            </div>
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
                    return $.campaigns.metrics.replied;
                  },
                  { count: campaign.counts.repliedContacts },
                )}
              </span>
            </div>
          </button>
        );
      })}
    </div>
  );
}

function CampaignsFilterBar() {
  const { t } = useTranslation();
  const statusFilter = useGet(campaignStatusFilter$);
  const setStatusFilter = useSet(setCampaignStatusFilter$);
  const statusLabel = useCampaignStatusLabel();

  const filterOptions: readonly {
    readonly value: CampaignStatusFilter;
    readonly label: string;
  }[] = [
    {
      value: "all",
      label: t(($) => {
        return $.campaigns.filters.all;
      }),
    },
    ...CAMPAIGN_STATUSES.map((status) => {
      return { value: status, label: statusLabel(status) };
    }),
  ];

  return (
    <div className="mb-5 flex flex-wrap gap-2">
      {filterOptions.map((option) => {
        return (
          <ToggleButton
            key={option.value}
            type="button"
            selected={statusFilter === option.value}
            onClick={() => {
              setStatusFilter(option.value);
            }}
          >
            {option.label}
          </ToggleButton>
        );
      })}
    </div>
  );
}

function CampaignsEmptyState({ onCreate }: { readonly onCreate: () => void }) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col items-center justify-center gap-3 rounded-2xl border border-border bg-card px-6 py-16 text-center">
      <Megaphone className="size-8 text-muted-foreground" />
      <p className="text-base font-medium text-foreground">
        {t(($) => {
          return $.campaigns.empty.title;
        })}
      </p>
      <p className="max-w-md text-sm text-muted-foreground">
        {t(($) => {
          return $.campaigns.empty.description;
        })}
      </p>
      <Button type="button" onClick={onCreate}>
        <Plus className="size-4" />
        {t(($) => {
          return $.campaigns.actions.newCampaign;
        })}
      </Button>
    </div>
  );
}

export function CampaignsPage() {
  const { t } = useTranslation();
  const setCreateOpen = useSet(setCreateCampaignDialogOpen$);
  const campaignsLoadable = useLastLoadable(campaignsList$);
  const effectiveSelectedLoadable = useLastLoadable(
    effectiveSelectedCampaignId$,
  );
  const detailLoadable = useLastLoadable(selectedCampaignDetail$);
  const connectorsLoadable = useLastLoadable(campaignSenderConnectors$);

  const selectedId =
    effectiveSelectedLoadable.state === "hasData"
      ? effectiveSelectedLoadable.data
      : null;
  const connectorsData =
    connectorsLoadable.state === "hasData"
      ? connectorsLoadable.data
      : { connectors: [], defaultConnectorId: null };

  return (
    <div
      data-testid="campaigns-page"
      className="flex min-h-0 flex-1 flex-col overflow-y-auto px-6 pb-8 pt-6"
    >
      <div className="mb-6 flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-col gap-1">
          <h1 className="text-2xl font-semibold tracking-tight text-foreground">
            {t(($) => {
              return $.campaigns.title;
            })}
          </h1>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.campaigns.subtitle;
            })}
          </p>
        </div>
        <Button
          type="button"
          onClick={() => {
            setCreateOpen(true);
          }}
        >
          <Plus className="size-4" />
          {t(($) => {
            return $.campaigns.actions.newCampaign;
          })}
        </Button>
      </div>

      <CampaignsFilterBar />

      {campaignsLoadable.state === "loading" ? (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-[320px_minmax(0,1fr)]">
          <div className="flex flex-col gap-3">
            <Skeleton className="h-24 w-full rounded-xl" />
            <Skeleton className="h-24 w-full rounded-xl" />
          </div>
          <Skeleton className="h-96 w-full rounded-2xl" />
        </div>
      ) : campaignsLoadable.state === "hasError" ? (
        <div className="rounded-xl border border-border bg-card p-6 text-sm text-muted-foreground">
          {t(($) => {
            return $.campaigns.loadError;
          })}
        </div>
      ) : campaignsLoadable.data.length === 0 ? (
        <CampaignsEmptyState
          onCreate={() => {
            setCreateOpen(true);
          }}
        />
      ) : (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-[320px_minmax(0,1fr)]">
          <CampaignListSidebar
            campaigns={campaignsLoadable.data}
            selectedId={selectedId}
          />
          <div className="min-w-0">
            {detailLoadable.state === "loading" ? (
              <Skeleton className="h-96 w-full rounded-2xl" />
            ) : detailLoadable.state === "hasData" && detailLoadable.data ? (
              <CampaignDetailPanel
                campaign={detailLoadable.data}
                connectorsData={connectorsData}
              />
            ) : (
              <div className="rounded-2xl border border-border bg-card p-8 text-center text-sm text-muted-foreground">
                {t(($) => {
                  return $.campaigns.selectPrompt;
                })}
              </div>
            )}
          </div>
        </div>
      )}

      <CreateCampaignDialog />
    </div>
  );
}
