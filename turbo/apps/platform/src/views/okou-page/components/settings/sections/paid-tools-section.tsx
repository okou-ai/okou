import { LoadingSkeleton } from "../../../../components/loading-skeleton.tsx";
import { cn } from "@okouai/ui";
import type { Select as SelectPrimitive } from "@base-ui/react/select";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import type { LucideIcon } from "lucide-react";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { Switch } from "@okouai/ui/components/ui/switch";
import {
  IMAGE_MODEL_PRICE_TIER,
  isImageModelRestrictedForPlan,
} from "@okouai/api-contracts/contracts/image-model-price-tiers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  PUBLIC_IMAGE_MODELS,
  resolveImageModel,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { dataRouterFamilyText } from "@okouai/api-contracts/contracts/data-router-tools";
import {
  paidToolsSettings$,
  type DataFamilySettings,
  type ImageModelSettings,
  type PaidToolsSettings,
  type PaidToolSettings,
} from "../../../../../signals/okou-page/settings/paid-tools.ts";
import { currentOrgInfo$ } from "../../../../../signals/auth.ts";
import { featureSwitches$ } from "../../../../../signals/external/feature-switch.ts";
import { billingStatusAsync$ } from "../../../../../signals/okou-page/billing.ts";
import {
  openSettingsBillingPlans$,
  settingsActionSignal$,
} from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import { isOrgAdmin$ } from "../../../../../signals/org.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { getToolCapabilityIcon } from "../../../../components/tool-capability-icons.ts";
import { ProBadge } from "../../model-provider-picker.tsx";
import { getMediaModelPriceTierLabel } from "../provider-ui-config.ts";
import { SettingsSectionHeading } from "../settings-section-heading.tsx";

function ToolToggleRow({
  tool,
  icon: Icon,
  title,
  description,
  grouped = false,
}: {
  readonly tool: PaidToolSettings | DataFamilySettings;
  readonly icon: LucideIcon;
  readonly title: string;
  readonly description: string;
  readonly grouped?: boolean;
}) {
  const { t } = useTranslation();
  const enabled = useLastLoadable(tool.enabled$);
  const [save, update] = useLoadableSet(tool.update$);
  const signal = useGet(settingsActionSignal$);
  const pending = save.state === "loading";
  const current = enabled.state === "hasData" ? enabled.data : false;
  const toggle = (checked: boolean) => {
    if (signal) {
      detach(update(checked, signal), Reason.DomCallback);
    }
  };
  return (
    <div
      className={cn(
        "flex flex-col gap-2 bg-card p-4",
        !grouped && "rounded-xl border border-surface-border",
      )}
    >
      <div className="flex items-center gap-3">
        <div className="flex size-8 shrink-0 items-center justify-center rounded-lg border border-gray-200 bg-gray-50 text-muted-foreground">
          <Icon size={18} />
        </div>
        <div className="min-w-0 flex-1 text-sm font-medium text-foreground">
          {title}
        </div>
        <Switch
          aria-label={title}
          checked={current}
          disabled={
            enabled.state !== "hasData" || pending || !signal || signal.aborted
          }
          onCheckedChange={toggle}
        />
      </div>
      <div className="flex flex-col gap-1">
        <p className="text-sm text-muted-foreground">{description}</p>
        {pending ? (
          <p role="status" className="text-sm text-muted-foreground">
            {t(($) => {
              return $.settings.paidTools.saving;
            })}
          </p>
        ) : save.state === "hasError" ? (
          <div className="flex flex-wrap items-center gap-2">
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.settings.paidTools.saveError;
              })}
            </p>
          </div>
        ) : null}
      </div>
    </div>
  );
}

function PaidToolRow({
  tool,
  grouped = false,
}: {
  readonly tool: PaidToolSettings;
  readonly grouped?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <ToolToggleRow
      tool={tool}
      icon={getToolCapabilityIcon(tool.toolId)}
      grouped={grouped}
      title={t(($) => {
        return $.settings.paidTools.tools[tool.toolId].name;
      })}
      description={t(($) => {
        return $.settings.paidTools.tools[tool.toolId].description;
      })}
    />
  );
}

/** Router owns family text; the App only selects the current locale. */
function DataFamilyRow({ tool }: { readonly tool: DataFamilySettings }) {
  const { i18n } = useTranslation();
  const locale = i18n.resolvedLanguage ?? i18n.language;
  return (
    <ToolToggleRow
      tool={tool}
      icon={getToolCapabilityIcon(tool.toolId)}
      title={dataRouterFamilyText(tool.family.title, locale, tool.family.id)}
      description={dataRouterFamilyText(
        tool.family.description,
        locale,
        tool.family.id,
      )}
    />
  );
}

function DataFamilyRows({
  settings,
}: {
  readonly settings: PaidToolsSettings;
}) {
  const families = useLoadable(settings.dataFamilies$);
  if (families.state !== "hasData") {
    return (
      <div className="lg:col-span-2">
        <PaidToolsLoadStatus failed={families.state === "hasError"} />
      </div>
    );
  }
  return families.data.map((tool) => {
    return <DataFamilyRow key={tool.toolId} tool={tool} />;
  });
}

interface ImageModelOption {
  readonly value: ImageModel;
  readonly label: string;
}

const IMAGE_MODEL_PICKER_ID = "image-model-picker";

function imageModelOption(model: ImageModel): ImageModelOption {
  return { value: model, label: IMAGE_MODEL_CONFIGS[model].label };
}

/** The public picker models, plus a stored model the picker no longer offers. */
function imageModelOptions(selected: ImageModel | null): ImageModelOption[] {
  const options: ImageModelOption[] = PUBLIC_IMAGE_MODELS.map(imageModelOption);
  if (
    selected &&
    !options.some((option) => {
      return option.value === selected;
    })
  ) {
    options.push(imageModelOption(selected));
  }
  return options;
}

function ImageModelItems({
  options,
  isRestricted,
}: {
  readonly options: readonly ImageModelOption[];
  readonly isRestricted: (model: ImageModel) => boolean;
}) {
  return options.map((option) => {
    const tier = IMAGE_MODEL_PRICE_TIER[option.value];
    return (
      <SelectItem key={option.value} value={option.value}>
        <span className="flex min-w-0 flex-1 items-center gap-2">
          <span className="min-w-0 flex-1 truncate">{option.label}</span>
          <span
            className="shrink-0 text-xs font-medium text-muted-foreground"
            aria-description={getMediaModelPriceTierLabel(tier)}
          >
            {tier}
          </span>
          {isRestricted(option.value) && <ProBadge />}
        </span>
      </SelectItem>
    );
  });
}

function ImageModelUpgradeDialog({
  open,
  onOpenChange,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        maxWidth="sm"
        finalFocus={() => {
          return document.getElementById(IMAGE_MODEL_PICKER_ID);
        }}
      >
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.billing.plans.upgradeTo;
              },
              {
                plan: t(($) => {
                  return $.billing.plans.pro.name;
                }),
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.workflows.automations.webhook.upgrade.adminHint;
            })}
          </DialogDescription>
        </DialogHeader>
      </DialogContent>
    </Dialog>
  );
}

function ImageModelRow({
  imageModel,
  toolEnabled,
}: {
  readonly imageModel: ImageModelSettings;
  readonly toolEnabled: PaidToolSettings["enabled$"];
}) {
  const { t } = useTranslation();
  const selected = useLastLoadable(imageModel.selected$);
  const enabled = useLastLoadable(toolEnabled);
  const draft = useGet(imageModel.draft$);
  const [save, update] = useLoadableSet(imageModel.update$);
  const signal = useGet(settingsActionSignal$);
  const billing = useLoadable(billingStatusAsync$);
  const paywallEnabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ImageModelPaywall] ===
    true;
  const admin = useLoadable(isOrgAdmin$);
  const openBillingPlans = useSet(openSettingsBillingPlans$);
  const showUpgrade = useGet(imageModel.upgradeDialogOpen$);
  const setShowUpgrade = useSet(imageModel.upgradeDialogOpen$);
  const label = t(($) => {
    return $.settings.paidTools.imageModel.label;
  });
  const pending = save.state === "loading";
  // The unsaved choice stays visible independently of the request lifecycle.
  // A successful save reconciles it with the stored preference.
  const preferred =
    draft ?? (selected.state === "hasData" ? selected.data : null);
  const planKey =
    billing.state === "hasData" ? (billing.data.planKey ?? null) : null;
  const isRestricted = (model: ImageModel) => {
    return paywallEnabled && isImageModelRestrictedForPlan(model, planKey);
  };
  const current =
    preferred && isRestricted(preferred) ? DEFAULT_IMAGE_MODEL : preferred;
  const options = imageModelOptions(current);
  const submit = (model: ImageModel) => {
    if (signal) {
      detach(update(model, signal), Reason.DomCallback);
    }
  };
  const handleChange = (
    value: string | null,
    details: SelectPrimitive.Root.ChangeEventDetails,
  ) => {
    const model = value === null ? undefined : resolveImageModel(value);
    if (!model || pending) {
      details.cancel();
      return;
    }
    if (
      model === current &&
      (details.reason === "none" || current !== preferred)
    ) {
      return;
    }
    if (isRestricted(model)) {
      if (admin.state === "hasData" && admin.data) {
        openBillingPlans("model_selection");
      } else {
        setShowUpgrade(true);
      }
      return;
    }
    submit(model);
  };
  return (
    <div className="flex flex-col gap-3 bg-card px-4 pb-4 sm:flex-row sm:items-center sm:gap-4">
      <div className="flex min-w-0 flex-1 flex-col gap-1">
        <div className="text-sm font-medium text-foreground">{label}</div>
        <div className="text-sm text-muted-foreground">
          {t(($) => {
            return $.settings.paidTools.imageModel.description;
          })}
        </div>
        {pending ? (
          <p role="status" className="text-sm text-muted-foreground">
            {t(($) => {
              return $.settings.paidTools.saving;
            })}
          </p>
        ) : save.state === "hasError" && draft ? (
          <div className="flex flex-wrap items-center gap-2">
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.settings.paidTools.imageModel.saveError;
              })}
            </p>
          </div>
        ) : null}
      </div>
      <div className="w-full shrink-0 sm:w-56">
        <Select
          items={options}
          value={current}
          disabled={
            current === null ||
            (paywallEnabled && billing.state !== "hasData") ||
            enabled.state !== "hasData" ||
            !enabled.data ||
            pending ||
            !signal ||
            signal.aborted
          }
          onValueChange={handleChange}
        >
          <SelectTrigger
            id={IMAGE_MODEL_PICKER_ID}
            aria-label={label}
            variant="neutral"
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent className="max-h-72">
            <ImageModelItems options={options} isRestricted={isRestricted} />
          </SelectContent>
        </Select>
        <ImageModelUpgradeDialog
          open={showUpgrade}
          onOpenChange={setShowUpgrade}
        />
      </div>
    </div>
  );
}

function ImageGenerationRows({
  tool,
  imageModel,
}: {
  readonly tool: PaidToolSettings;
  readonly imageModel: ImageModelSettings;
}) {
  return (
    <div className="overflow-hidden rounded-xl border border-surface-border lg:col-span-2">
      <PaidToolRow tool={tool} grouped />
      <ImageModelRow imageModel={imageModel} toolEnabled={tool.enabled$} />
    </div>
  );
}

function PaidToolsLoadStatus({
  failed = false,
}: {
  readonly failed?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-3">
      {failed ? (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.settings.paidTools.loadError;
          })}
        </p>
      ) : (
        <LoadingSkeleton
          label={t(($) => {
            return $.settings.paidTools.loading;
          })}
        />
      )}
    </div>
  );
}

function PaidToolsContent({
  settings,
}: {
  readonly settings: PaidToolsSettings;
}) {
  const { t } = useTranslation();
  const loadable = useLastLoadable(settings.disabledTools$);
  const workspace = useLoadable(currentOrgInfo$);
  return (
    <div className="flex flex-col gap-4">
      {loadable.state !== "hasData" ? (
        <PaidToolsLoadStatus failed={loadable.state === "hasError"} />
      ) : (
        <>
          <div className="grid grid-cols-1 gap-3 lg:grid-cols-2">
            <PaidToolRow tool={settings.webSearch} />
            <DataFamilyRows settings={settings} />
            <ImageGenerationRows
              tool={settings.imageGeneration}
              imageModel={settings.imageModel}
            />
          </div>
          <p className="text-xs text-muted-foreground">
            {workspace.state === "hasData" && workspace.data && (
              <>
                <span>
                  {t(
                    ($) => {
                      return $.settings.paidTools.scope;
                    },
                    {
                      workspace: workspace.data.name,
                    },
                  )}
                </span>{" "}
              </>
            )}
            <span>
              {t(($) => {
                return $.settings.paidTools.timing;
              })}
            </span>
          </p>
        </>
      )}
    </div>
  );
}

export function PaidToolsSection() {
  const settings = useLoadable(paidToolsSettings$);
  if (settings.state !== "hasData" || !settings.data) {
    return <PaidToolsLoadStatus />;
  }
  return <PaidToolsContent key={settings.data.key} settings={settings.data} />;
}

export function ToolsSection() {
  const { t } = useTranslation();
  return (
    <section className="flex flex-col gap-3">
      <SettingsSectionHeading
        title={t(($) => {
          return $.settings.paidTools.title;
        })}
      />
      <PaidToolsSection />
    </section>
  );
}
