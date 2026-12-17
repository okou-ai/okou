import type {
  CampaignDetail,
  CampaignEmail,
  CampaignEmailCounts,
  CampaignEmailTab,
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
  Input,
  Textarea,
  ToggleButton,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertTriangle,
  Mail,
  Pencil,
  RotateCcw,
  SkipForward,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import { nowDate } from "../../lib/time.ts";
import {
  selectedEmailTab$,
  setCampaignEmailTab$,
  setShowSkippedEmails$,
  showSkippedEmails$,
  updateCampaignEmail$,
} from "../../signals/campaigns/campaigns-page.ts";
import {
  closeEditEmailDialog$,
  editEmailDialog$,
  openEditEmailDialog$,
  updateEditEmailDialog$,
} from "../../signals/campaigns/campaigns-page-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { EmailDeliveryStateBadge } from "./campaign-badges.tsx";

function computeEmailCounts(
  emails: readonly CampaignEmail[],
): CampaignEmailCounts {
  let drafts = 0;
  let queued = 0;
  let sent = 0;
  let replied = 0;
  let skipped = 0;
  for (const email of emails) {
    switch (email.deliveryState) {
      case "draft": {
        drafts += 1;
        break;
      }
      case "queued": {
        queued += 1;
        break;
      }
      case "sent": {
        sent += 1;
        break;
      }
      case "replied": {
        replied += 1;
        break;
      }
      case "skipped": {
        skipped += 1;
        break;
      }
    }
  }
  return { all: emails.length, drafts, queued, sent, replied, skipped };
}

function matchesEmailTab(
  email: CampaignEmail,
  tab: CampaignEmailTab,
  showSkippedOnly: boolean,
): boolean {
  if (showSkippedOnly) {
    return email.deliveryState === "skipped";
  }
  switch (tab) {
    case "all": {
      return true;
    }
    case "drafts": {
      return email.deliveryState === "draft";
    }
    case "queued": {
      return email.deliveryState === "queued";
    }
    case "sent": {
      return email.deliveryState === "sent";
    }
    case "replied": {
      return email.deliveryState === "replied";
    }
  }
}

function EditEmailFormFields() {
  const { t } = useTranslation();
  const dialog = useGet(editEmailDialog$);
  const updateDialog = useSet(updateEditEmailDialog$);

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-col gap-1">
        <label
          htmlFor="campaign-email-delay"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.emails.delayDaysLabel;
          })}
        </label>
        <Input
          id="campaign-email-delay"
          type="number"
          min={0}
          max={365}
          value={dialog.delayDays}
          onChange={(event) => {
            updateDialog({ delayDays: event.target.value });
          }}
          className="w-32"
        />
      </div>
      <div className="flex flex-col gap-1">
        <label
          htmlFor="campaign-email-subject"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.emails.subjectLabel;
          })}
        </label>
        <Input
          id="campaign-email-subject"
          value={dialog.subject}
          onChange={(event) => {
            updateDialog({ subject: event.target.value });
          }}
        />
      </div>
      <div className="flex flex-col gap-1">
        <label
          htmlFor="campaign-email-body"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.emails.bodyLabel;
          })}
        </label>
        <Textarea
          id="campaign-email-body"
          rows={7}
          value={dialog.body}
          onChange={(event) => {
            updateDialog({ body: event.target.value });
          }}
        />
      </div>
    </div>
  );
}

function EditEmailDialog({ campaignId }: { readonly campaignId: string }) {
  const { t } = useTranslation();
  const dialog = useGet(editEmailDialog$);
  const closeDialog = useSet(closeEditEmailDialog$);
  const [updateLoadable, updateEmail] = useLoadableSet(updateCampaignEmail$);
  const pageSignal = useGet(pageSignal$);

  if (!dialog.email) {
    return null;
  }
  const email = dialog.email;

  const handleSave = () => {
    const parsedDelay = Number.parseInt(dialog.delayDays.trim(), 10);
    const validDelay =
      Number.isFinite(parsedDelay) && parsedDelay >= 0 && parsedDelay <= 365
        ? parsedDelay
        : email.delayDays;
    detach(
      (async () => {
        await updateEmail(
          campaignId,
          email.id,
          {
            delayDays: validDelay,
            subject:
              dialog.subject.trim().length > 0 ? dialog.subject.trim() : null,
            body: dialog.body.trim().length > 0 ? dialog.body.trim() : null,
          },
          pageSignal,
        );
        closeDialog();
      })(),
      Reason.DomCallback,
      "update campaign email",
    );
  };

  return (
    <Dialog
      open
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          closeDialog();
        }
      }}
    >
      <DialogContent maxWidth="xl">
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.campaigns.emails.editDialogTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(
              ($) => {
                return $.campaigns.emails.editDialogDescription;
              },
              { name: email.contactName, step: email.sequenceStep },
            )}
          </DialogDescription>
        </DialogHeader>
        <EditEmailFormFields />
        <DialogFooter>
          <Button type="button" variant="outline" onClick={closeDialog}>
            {t(($) => {
              return $.campaigns.actions.cancel;
            })}
          </Button>
          <Button
            type="button"
            disabled={updateLoadable?.state === "loading"}
            onClick={handleSave}
          >
            {t(($) => {
              return $.campaigns.actions.save;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function EmailFilterBar({ counts }: { readonly counts: CampaignEmailCounts }) {
  const { t } = useTranslation();
  const emailTab = useGet(selectedEmailTab$);
  const showSkipped = useGet(showSkippedEmails$);
  const setEmailTab = useSet(setCampaignEmailTab$);
  const setShowSkipped = useSet(setShowSkippedEmails$);

  const tabs: readonly {
    readonly key: CampaignEmailTab;
    readonly label: string;
    readonly count: number;
  }[] = [
    {
      key: "all",
      label: t(($) => {
        return $.campaigns.emails.tabs.all;
      }),
      count: counts.all,
    },
    {
      key: "drafts",
      label: t(($) => {
        return $.campaigns.emails.tabs.drafts;
      }),
      count: counts.drafts,
    },
    {
      key: "queued",
      label: t(($) => {
        return $.campaigns.emails.tabs.queued;
      }),
      count: counts.queued,
    },
    {
      key: "sent",
      label: t(($) => {
        return $.campaigns.emails.tabs.sent;
      }),
      count: counts.sent,
    },
    {
      key: "replied",
      label: t(($) => {
        return $.campaigns.emails.tabs.replied;
      }),
      count: counts.replied,
    },
  ];

  return (
    <div className="flex flex-wrap items-center gap-2">
      {tabs.map((tab) => {
        return (
          <ToggleButton
            key={tab.key}
            type="button"
            selected={!showSkipped && emailTab === tab.key}
            onClick={() => {
              setEmailTab(tab.key);
            }}
          >
            <span>{tab.label}</span>
            <span className="ml-1 text-xs text-muted-foreground">
              {tab.count}
            </span>
          </ToggleButton>
        );
      })}
      {counts.skipped > 0 && (
        <ToggleButton
          type="button"
          selected={showSkipped}
          onClick={() => {
            setShowSkipped(!showSkipped);
          }}
        >
          <span>
            {t(($) => {
              return $.campaigns.emailState.skipped;
            })}
          </span>
          <span className="ml-1 text-xs text-muted-foreground">
            {counts.skipped}
          </span>
        </ToggleButton>
      )}
    </div>
  );
}

function CampaignEmailRow({
  email,
  busy,
  onEdit,
  onToggleSkip,
}: {
  readonly email: CampaignEmail;
  readonly busy: boolean;
  readonly onEdit: () => void;
  readonly onToggleSkip: () => void;
}) {
  const { t } = useTranslation();
  const displaySubject =
    email.subject ??
    email.mailDraft?.subject ??
    t(($) => {
      return $.campaigns.emails.untitledSubject;
    });
  const hasBounces = (email.mailDraft?.bounces?.length ?? 0) > 0;
  const canEditOrSkip =
    email.deliveryState !== "sent" && email.deliveryState !== "replied";

  return (
    <div
      data-testid="campaign-email-row"
      className="flex flex-col gap-2 rounded-xl border border-border bg-card p-4"
    >
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
          <span className="font-medium text-foreground">
            {email.contactName}
          </span>
          {email.contactEmail && (
            <span className="text-xs text-muted-foreground">
              {email.contactEmail}
            </span>
          )}
          <Badge className="text-xs text-muted-foreground">
            {email.sequenceStep === 0
              ? t(($) => {
                  return $.campaigns.emails.stepInitial;
                })
              : t(
                  ($) => {
                    return $.campaigns.emails.stepFollowUp;
                  },
                  { step: email.sequenceStep, days: email.delayDays },
                )}
          </Badge>
          <EmailDeliveryStateBadge state={email.deliveryState} />
          {email.mailDraft && (
            <Badge className="text-xs text-muted-foreground">
              {email.mailDraft.provider === "gmail"
                ? t(($) => {
                    return $.campaigns.providers.gmail;
                  })
                : t(($) => {
                    return $.campaigns.providers.outlook;
                  })}
            </Badge>
          )}
          {hasBounces && (
            <Badge className="border-destructive/40 text-xs text-destructive">
              <AlertTriangle className="size-3" />
              {t(($) => {
                return $.campaigns.emails.bounced;
              })}
            </Badge>
          )}
        </div>
        {canEditOrSkip && (
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy}
              onClick={onEdit}
            >
              <Pencil className="size-3.5" />
              {t(($) => {
                return $.campaigns.emails.editButton;
              })}
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy}
              onClick={onToggleSkip}
            >
              {email.deliveryState === "skipped" ? (
                <>
                  <RotateCcw className="size-3.5" />
                  {t(($) => {
                    return $.campaigns.emails.restoreButton;
                  })}
                </>
              ) : (
                <>
                  <SkipForward className="size-3.5" />
                  {t(($) => {
                    return $.campaigns.emails.skipButton;
                  })}
                </>
              )}
            </Button>
          </div>
        )}
      </div>
      <div className="flex flex-col gap-1">
        <p className="text-sm font-medium text-foreground">{displaySubject}</p>
        {email.body && (
          <p className="line-clamp-2 whitespace-pre-line text-xs text-muted-foreground">
            {email.body}
          </p>
        )}
      </div>
    </div>
  );
}

export function CampaignEmailsTab({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const emailTab = useGet(selectedEmailTab$);
  const showSkipped = useGet(showSkippedEmails$);
  const openEditDialog = useSet(openEditEmailDialog$);
  const [updateLoadable, updateEmail] = useLoadableSet(updateCampaignEmail$);
  const pageSignal = useGet(pageSignal$);

  const counts = computeEmailCounts(campaign.emails);
  const visibleEmails = campaign.emails.filter((email) => {
    return matchesEmailTab(email, emailTab, showSkipped);
  });

  const handleToggleSkip = (email: CampaignEmail) => {
    const nextSkippedAt =
      email.deliveryState === "skipped" ? null : nowDate().toISOString();
    detach(
      updateEmail(
        campaign.id,
        email.id,
        { skippedAt: nextSkippedAt },
        pageSignal,
      ),
      Reason.DomCallback,
      "toggle campaign email skip",
    );
  };

  return (
    <div className="flex flex-col gap-4">
      <EmailFilterBar counts={counts} />

      {visibleEmails.length === 0 ? (
        <div className="flex flex-col items-center justify-center gap-2 rounded-xl border border-border bg-muted/20 px-6 py-10 text-center">
          <Mail className="size-6 text-muted-foreground" />
          <p className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.campaigns.emails.emptyTitle;
            })}
          </p>
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return $.campaigns.emails.emptyDescription;
            })}
          </p>
        </div>
      ) : (
        <div className="flex flex-col gap-2">
          {visibleEmails.map((email) => {
            return (
              <CampaignEmailRow
                key={email.id}
                email={email}
                busy={updateLoadable?.state === "loading"}
                onEdit={() => {
                  openEditDialog(email);
                }}
                onToggleSkip={() => {
                  handleToggleSkip(email);
                }}
              />
            );
          })}
        </div>
      )}

      <EditEmailDialog campaignId={campaign.id} />
    </div>
  );
}
