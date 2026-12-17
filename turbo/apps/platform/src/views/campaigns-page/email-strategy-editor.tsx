import type {
  CampaignEmailTemplate,
  CampaignSenderConnector,
  UpdateCampaignEmailStrategyInput,
} from "@okouai/api-contracts/contracts/campaign";
import {
  Badge,
  Button,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Textarea,
  ToggleButton,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { AlertTriangle, Check, Mail, Plus, Sparkles, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  buildEditorStateFromDraft,
  type EmailStrategyDraft,
  type EmailStrategyEditorSignals,
} from "../../signals/campaigns/email-strategy-editor-signals.ts";
import { detach, Reason } from "../../signals/utils.ts";

const NO_SENDER_VALUE = "__none__";

interface EmailStrategyEditorProps {
  readonly syncKey: string;
  readonly signals: EmailStrategyEditorSignals;
  readonly initialStrategy: EmailStrategyDraft;
  readonly connectors: readonly CampaignSenderConnector[];
  readonly defaultConnectorId: string | null;
  readonly saving: boolean;
  readonly onSave: (
    input: UpdateCampaignEmailStrategyInput & {
      readonly strategy: string;
      readonly templates: CampaignEmailTemplate[];
    },
  ) => Promise<void>;
}

function connectorDisplayLabel(
  connector: CampaignSenderConnector,
  gmailLabel: string,
  outlookLabel: string,
): string {
  const provider =
    connector.connectorSlug === "gmail" ? gmailLabel : outlookLabel;
  const account = connector.externalEmail ?? connector.displayName ?? provider;
  return `${account} (${provider})`;
}

function TemplateSelectorField({
  templates,
  activeKey,
  onSelect,
}: {
  readonly templates: readonly CampaignEmailTemplate[];
  readonly activeKey: string | undefined;
  readonly onSelect: (key: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-2">
      <span className="text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.campaigns.strategy.templatesLabel;
        })}
      </span>
      <div className="flex flex-wrap gap-2">
        {templates.map((tpl) => {
          return (
            <ToggleButton
              key={tpl.key}
              type="button"
              selected={tpl.key === activeKey}
              onClick={() => {
                onSelect(tpl.key);
              }}
            >
              <span>{tpl.label}</span>
              {tpl.recommended && (
                <Badge className="ml-1 border-primary/40 bg-brand-subtle text-[10px] text-brand-text">
                  <Sparkles className="size-3" />
                  {t(($) => {
                    return $.campaigns.strategy.recommended;
                  })}
                </Badge>
              )}
            </ToggleButton>
          );
        })}
      </div>
    </div>
  );
}

function SenderConnectorField({
  connectors,
  senderConnectorId,
  onSelectConnector,
}: {
  readonly connectors: readonly CampaignSenderConnector[];
  readonly senderConnectorId: string | null;
  readonly onSelectConnector: (connectorId: string | null) => void;
}) {
  const { t } = useTranslation();
  const gmailLabel = t(($) => {
    return $.campaigns.providers.gmail;
  });
  const outlookLabel = t(($) => {
    return $.campaigns.providers.outlook;
  });
  const selectedConnector = connectors.find((item) => {
    return item.id === senderConnectorId;
  });

  return (
    <div className="flex flex-col gap-1.5">
      <span className="text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.campaigns.strategy.senderLabel;
        })}
      </span>
      {connectors.length === 0 ? (
        <div className="flex items-center gap-2 rounded-lg border border-border bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
          <Mail className="size-4 shrink-0" />
          <span>
            {t(($) => {
              return $.campaigns.strategy.noSenderConnected;
            })}
          </span>
        </div>
      ) : (
        <div className="flex flex-col gap-1.5">
          <Select
            value={senderConnectorId ?? NO_SENDER_VALUE}
            onValueChange={(value) => {
              onSelectConnector(
                !value || value === NO_SENDER_VALUE ? null : String(value),
              );
            }}
          >
            <SelectTrigger
              aria-label={t(($) => {
                return $.campaigns.strategy.senderLabel;
              })}
            >
              <SelectValue>
                {selectedConnector
                  ? connectorDisplayLabel(
                      selectedConnector,
                      gmailLabel,
                      outlookLabel,
                    )
                  : t(($) => {
                      return $.campaigns.strategy.senderUnset;
                    })}
              </SelectValue>
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NO_SENDER_VALUE}>
                {t(($) => {
                  return $.campaigns.strategy.senderUnset;
                })}
              </SelectItem>
              {connectors.map((connector) => {
                return (
                  <SelectItem key={connector.id} value={connector.id}>
                    {connectorDisplayLabel(connector, gmailLabel, outlookLabel)}
                  </SelectItem>
                );
              })}
            </SelectContent>
          </Select>
          {selectedConnector?.needsReconnect && (
            <div className="flex items-center gap-1.5 text-xs text-destructive">
              <AlertTriangle className="size-3.5 shrink-0" />
              <span>
                {t(($) => {
                  return $.campaigns.strategy.senderNeedsReconnect;
                })}
              </span>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function FollowUpDaysField({
  followUpDays,
  newDayInput,
  onNewDayInputChange,
  onAddDay,
  onRemoveDay,
}: {
  readonly followUpDays: readonly number[];
  readonly newDayInput: string;
  readonly onNewDayInputChange: (value: string) => void;
  readonly onAddDay: () => void;
  readonly onRemoveDay: (day: number) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-1.5">
      <span className="text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.campaigns.strategy.followUpLabel;
        })}
      </span>
      <div className="flex flex-wrap items-center gap-1.5">
        {followUpDays.length === 0 ? (
          <span className="text-xs text-muted-foreground">
            {t(($) => {
              return $.campaigns.strategy.noFollowUps;
            })}
          </span>
        ) : (
          followUpDays.map((day) => {
            return (
              <Badge key={day} className="gap-1 text-xs">
                <span>
                  {t(
                    ($) => {
                      return $.campaigns.strategy.dayChip;
                    },
                    { day },
                  )}
                </span>
                <Button
                  type="button"
                  variant="quiet"
                  size="icon-xs"
                  aria-label={t(
                    ($) => {
                      return $.campaigns.strategy.removeFollowUpDay;
                    },
                    { day },
                  )}
                  onClick={() => {
                    onRemoveDay(day);
                  }}
                >
                  <X className="size-3" />
                </Button>
              </Badge>
            );
          })
        )}
        {followUpDays.length < 10 && (
          <div className="flex items-center gap-1.5">
            <Input
              type="number"
              min={1}
              max={365}
              value={newDayInput}
              onChange={(event) => {
                onNewDayInputChange(event.target.value);
              }}
              onKeyDown={(event) => {
                if (event.key === "Enter") {
                  event.preventDefault();
                  onAddDay();
                }
              }}
              placeholder={t(($) => {
                return $.campaigns.strategy.addDayPlaceholder;
              })}
              aria-label={t(($) => {
                return $.campaigns.strategy.addDayPlaceholder;
              })}
              className="h-8 w-24 text-xs"
            />
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onAddDay}
            >
              <Plus className="size-3.5" />
              {t(($) => {
                return $.campaigns.strategy.addDay;
              })}
            </Button>
          </div>
        )}
      </div>
    </div>
  );
}

function TemplateEditorFields({
  template,
  onChange,
}: {
  readonly template: CampaignEmailTemplate;
  readonly onChange: (
    patch: Partial<Pick<CampaignEmailTemplate, "subject" | "body">>,
  ) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3 rounded-lg border border-border bg-muted/20 p-3">
      <div className="flex flex-col gap-1">
        <label
          htmlFor={`strategy-subject-${template.key}`}
          className="text-xs font-medium text-muted-foreground"
        >
          {t(($) => {
            return $.campaigns.strategy.subjectLabel;
          })}
        </label>
        <Input
          id={`strategy-subject-${template.key}`}
          value={template.subject}
          onChange={(event) => {
            onChange({ subject: event.target.value });
          }}
        />
      </div>
      <div className="flex flex-col gap-1">
        <label
          htmlFor={`strategy-body-${template.key}`}
          className="text-xs font-medium text-muted-foreground"
        >
          {t(($) => {
            return $.campaigns.strategy.bodyLabel;
          })}
        </label>
        <Textarea
          id={`strategy-body-${template.key}`}
          rows={5}
          value={template.body}
          onChange={(event) => {
            onChange({ body: event.target.value });
          }}
        />
      </div>
    </div>
  );
}

export function EmailStrategyEditor({
  syncKey,
  signals,
  initialStrategy,
  connectors,
  defaultConnectorId,
  saving,
  onSave,
}: EmailStrategyEditorProps) {
  const { t } = useTranslation();
  const storedState = useGet(signals.state$);
  const initIfNeeded = useSet(signals.initIfNeeded$);
  const selectTemplate = useSet(signals.selectTemplate$);
  const updateActiveTemplate = useSet(signals.updateActiveTemplate$);
  const setSenderConnectorId = useSet(signals.setSenderConnectorId$);
  const setNewDayInput = useSet(signals.setNewDayInput$);
  const addFollowUpDay = useSet(signals.addFollowUpDay$);
  const removeFollowUpDay = useSet(signals.removeFollowUpDay$);
  const markSaved = useSet(signals.markSaved$);
  const buildSaveInput = useSet(signals.buildSaveInput$);

  const viewState =
    storedState?.syncKey === syncKey
      ? storedState
      : buildEditorStateFromDraft(syncKey, initialStrategy, defaultConnectorId);

  const activeTemplate =
    viewState.templates.find((tpl) => {
      return tpl.key === viewState.selectedKey;
    }) ?? viewState.templates[0];

  const ensureInit = () => {
    initIfNeeded(syncKey, initialStrategy, defaultConnectorId);
  };

  const handleSubmit = async () => {
    ensureInit();
    const payload = buildSaveInput(initialStrategy, defaultConnectorId);
    if (!payload) {
      return;
    }
    markSaved(false);
    await onSave(payload);
    markSaved(true);
  };

  return (
    <div className="flex flex-col gap-4">
      <TemplateSelectorField
        templates={viewState.templates}
        activeKey={activeTemplate?.key}
        onSelect={(key) => {
          ensureInit();
          selectTemplate(key);
        }}
      />
      <SenderConnectorField
        connectors={connectors}
        senderConnectorId={viewState.senderConnectorId}
        onSelectConnector={(connectorId) => {
          ensureInit();
          setSenderConnectorId(connectorId);
        }}
      />
      <FollowUpDaysField
        followUpDays={viewState.followUpDays}
        newDayInput={viewState.newDayInput}
        onNewDayInputChange={(value) => {
          ensureInit();
          setNewDayInput(value);
        }}
        onAddDay={() => {
          ensureInit();
          addFollowUpDay();
        }}
        onRemoveDay={(day) => {
          ensureInit();
          removeFollowUpDay(day);
        }}
      />
      {activeTemplate && (
        <TemplateEditorFields
          template={activeTemplate}
          onChange={(patch) => {
            ensureInit();
            updateActiveTemplate(patch);
          }}
        />
      )}
      <div className="flex items-center justify-end gap-2">
        {viewState.savedNotice && (
          <span className="inline-flex items-center gap-1 text-xs text-brand-text">
            <Check className="size-3.5" />
            {t(($) => {
              return $.campaigns.strategy.saved;
            })}
          </span>
        )}
        <Button
          type="button"
          disabled={
            saving ||
            !activeTemplate?.subject.trim() ||
            !activeTemplate?.body.trim()
          }
          onClick={() => {
            detach(
              handleSubmit(),
              Reason.DomCallback,
              "save campaign email strategy",
            );
          }}
        >
          {saving
            ? t(($) => {
                return $.campaigns.strategy.saving;
              })
            : t(($) => {
                return $.campaigns.strategy.save;
              })}
        </Button>
      </div>
    </div>
  );
}
