import type { Select as SelectPrimitive } from "@base-ui/react/select";
import {
  IMAGE_MODEL_PRICE_TIER,
  isImageModelRestrictedForPlan,
} from "@okouai/api-contracts/contracts/image-model-price-tiers";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  PUBLIC_IMAGE_MODELS,
  EXPANDED_IMAGE_MODELS,
  isExpandedImageModel,
  resolveImageModel,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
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
import { useGet, useLoadable, useSet } from "ccstate-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../../signals/external/feature-switch.ts";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { billingStatusAsync$ } from "../../../signals/okou-page/billing.ts";
import type { ImageModelUpgradeDialogSignals } from "../../../signals/okou-page/image-model-picker.ts";
import {
  openSettingsBillingPlans$,
  openSettingsBillingPlansDialog$,
} from "../../../signals/okou-page/settings/settings-dialog.ts";
import { isOrgAdmin$ } from "../../../signals/org.ts";
import { pageSignal$ } from "../../../signals/page-signal.ts";
import { detach, Reason } from "../../../signals/utils.ts";
import { ProBadge } from "./model-provider-picker.tsx";
import { getMediaModelPriceTierLabel } from "./settings/provider-ui-config.ts";

const IMAGE_MODEL_PICKER_VENDORS = [
  "OpenAI",
  "Google",
  "ByteDance",
  "Recraft",
  "Alibaba",
  "Black Forest Labs",
] as const satisfies readonly (typeof IMAGE_MODEL_CONFIGS)[ImageModel]["vendor"][];

const IMAGE_MODELS_HIDDEN_WHEN_EXPANDED: ReadonlySet<ImageModel> = new Set([
  "fal-ai/nano-banana-2",
  "fal-ai/flux-2-pro",
  "fal-ai/bytedance/seedream/v4/text-to-image",
]);

function imageModelLabel(model: ImageModel) {
  return IMAGE_MODEL_CONFIGS[model].label;
}

function imageModelOptions(
  current: ImageModel | null,
  expandedModelsEnabled: boolean,
) {
  const models: readonly ImageModel[] = expandedModelsEnabled
    ? [...PUBLIC_IMAGE_MODELS, ...EXPANDED_IMAGE_MODELS]
    : PUBLIC_IMAGE_MODELS;
  const withCurrent =
    current && !models.includes(current) ? [...models, current] : models;
  const options = expandedModelsEnabled
    ? withCurrent.filter((model) => {
        return !IMAGE_MODELS_HIDDEN_WHEN_EXPANDED.has(model);
      })
    : withCurrent;
  const sorted = IMAGE_MODEL_PICKER_VENDORS.flatMap((vendor) => {
    return options.filter((model) => {
      return IMAGE_MODEL_CONFIGS[model].vendor === vendor;
    });
  });
  return sorted.map((value) => {
    return { value, label: imageModelLabel(value) };
  });
}

function ImageModelUpgradeDialog({
  signals,
}: {
  readonly signals: ImageModelUpgradeDialogSignals;
}) {
  const { t } = useTranslation();
  const open = useGet(signals.open$);
  const setOpen = useSet(signals.open$);
  const finalFocus = useSet(signals.finalFocus$);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogContent maxWidth="sm" finalFocus={finalFocus}>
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

export function ImageModelPicker({
  composer = false,
  preferred,
  label,
  disabled,
  onSelect,
  upgrade,
  trigger,
}: {
  readonly composer?: boolean;
  readonly preferred: ImageModel | null;
  readonly label: string;
  readonly disabled: boolean;
  readonly onSelect: (model: ImageModel) => void;
  readonly upgrade: ImageModelUpgradeDialogSignals;
  readonly trigger?: {
    readonly className: string;
    readonly leadingIcon: ReactNode;
  };
}) {
  const bindTrigger = useSet(upgrade.bindTrigger$);
  const setShowUpgrade = useSet(upgrade.open$);
  const billing = useLoadable(billingStatusAsync$);
  const admin = useLoadable(isOrgAdmin$);
  const openBillingPlans = useSet(openSettingsBillingPlans$);
  const openBillingPlansDialog = useSet(openSettingsBillingPlansDialog$);
  const pageSignal = useGet(pageSignal$);
  const planKey =
    billing.state === "hasData" ? (billing.data.planKey ?? null) : null;
  const isRestricted = (model: ImageModel) => {
    return isImageModelRestrictedForPlan(model, planKey);
  };
  const switches = useLoadable(featureSwitches$);
  const expandedModelsEnabled =
    switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.ExpandedImageModels];
  const current =
    preferred &&
    (isRestricted(preferred) ||
      (!expandedModelsEnabled && isExpandedImageModel(preferred)))
      ? DEFAULT_IMAGE_MODEL
      : preferred;
  const options = imageModelOptions(current, expandedModelsEnabled);
  const unavailable =
    disabled || current === null || billing.state !== "hasData";
  const handleChange = (
    value: string | null,
    details: SelectPrimitive.Root.ChangeEventDetails,
  ) => {
    const model = value === null ? undefined : resolveImageModel(value);
    if (!model || unavailable) {
      details.cancel();
      return;
    }
    if (
      model === current &&
      (details.reason === "none" || current !== preferred || composer)
    ) {
      return;
    }
    if (isRestricted(model)) {
      if (admin.state === "hasData" && admin.data) {
        if (composer) {
          detach(
            openBillingPlansDialog("model_selection", pageSignal),
            Reason.DomCallback,
          );
        } else {
          openBillingPlans("model_selection");
        }
      } else {
        setShowUpgrade(true);
      }
      return;
    }
    onSelect(model);
  };
  return (
    <>
      <Select
        items={options}
        value={current}
        disabled={unavailable}
        onValueChange={handleChange}
      >
        <SelectTrigger
          ref={bindTrigger}
          aria-label={label}
          variant={composer || trigger ? "default" : "neutral"}
          className={
            composer
              ? "h-8 w-auto min-w-0 max-w-40 gap-1 border-transparent bg-transparent px-2 text-xs text-muted-foreground hover:bg-state-hover [&>[data-slot=select-icon]>svg]:size-3"
              : trigger?.className
          }
        >
          {trigger?.leadingIcon}
          <SelectValue>{current && imageModelLabel(current)}</SelectValue>
        </SelectTrigger>
        <SelectContent
          className="max-h-72"
          side={composer ? "top" : "bottom"}
          align={composer ? "start" : "center"}
        >
          {options.map((option) => {
            const tier = IMAGE_MODEL_PRICE_TIER[option.value];
            return (
              <SelectItem key={option.value} value={option.value}>
                <span className="flex min-w-0 flex-1 items-center gap-2">
                  <span className="min-w-0 flex-1 truncate">
                    {option.label}
                  </span>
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
          })}
        </SelectContent>
      </Select>
      <ImageModelUpgradeDialog signals={upgrade} />
    </>
  );
}
