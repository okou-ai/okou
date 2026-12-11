import type { Select as SelectPrimitive } from "@base-ui/react/select";
import {
  IMAGE_MODEL_PRICE_TIER,
  isImageModelRestrictedForPlan,
} from "@okouai/api-contracts/contracts/image-model-price-tiers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  PUBLIC_IMAGE_MODELS,
  EXPANDED_IMAGE_MODELS,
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
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { featureSwitches$ } from "../../../signals/external/feature-switch.ts";
import { billingStatusAsync$ } from "../../../signals/okou-page/billing.ts";
import type { ImageModelUpgradeDialogSignals } from "../../../signals/okou-page/image-model-picker.ts";
import {
  openSettingsBillingPlans$,
  openSettingsBillingPlansDialog$,
} from "../../../signals/okou-page/settings/settings-dialog.ts";
import { isOrgAdmin$ } from "../../../signals/org.ts";
import { pageSignal$ } from "../../../signals/page-signal.ts";
import { detach, Reason } from "../../../signals/utils.ts";
import {
  ImageModelLogo,
  type ImageModelLogoVendor,
} from "./image-model-logo.tsx";
import { ProBadge } from "./model-provider-picker.tsx";
import { getMediaModelPriceTierLabel } from "./settings/provider-ui-config.ts";

const IMAGE_MODEL_PICKER_VENDORS = [
  "OpenAI",
  "Google",
  "ByteDance",
  "Recraft",
  "Alibaba",
  "Black Forest Labs",
] as const satisfies readonly ((typeof IMAGE_MODEL_CONFIGS)[ImageModel]["vendor"] &
  ImageModelLogoVendor)[];

const HIDDEN_IMAGE_MODELS: ReadonlySet<ImageModel> = new Set([
  "fal-ai/nano-banana-2",
  "fal-ai/flux-2-pro",
  "fal-ai/bytedance/seedream/v4/text-to-image",
]);

function imageModelLabel(model: ImageModel) {
  return IMAGE_MODEL_CONFIGS[model].label;
}

function imageModelOptions(current: ImageModel | null) {
  const models: readonly ImageModel[] = [
    ...PUBLIC_IMAGE_MODELS,
    ...EXPANDED_IMAGE_MODELS,
  ];
  const withCurrent =
    current && !models.includes(current) ? [...models, current] : models;
  const options = withCurrent.filter((model) => {
    return !HIDDEN_IMAGE_MODELS.has(model);
  });
  return IMAGE_MODEL_PICKER_VENDORS.flatMap((vendor) => {
    return options
      .filter((model) => {
        return IMAGE_MODEL_CONFIGS[model].vendor === vendor;
      })
      .map((value) => {
        return { value, label: imageModelLabel(value), vendor };
      });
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

function useImageModelDescriptions(): Partial<Record<ImageModel, string>> {
  const { t } = useTranslation();
  return {
    "gpt-image-2": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.gptImage2;
    }),
    "gpt-image-2.5-flare": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.gptImage25Flare;
    }),
    "gpt-image-2.5-sunburst": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions
        .gptImage25Sunburst;
    }),
    "openai/gpt-image-2.6-sunburst": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions
        .gptImage26Sunburst;
    }),
    "google/nano-banana-2-lite": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.nanoBanana2Lite;
    }),
    "google/gemini-nano-banana-2.1": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.nanoBanana21;
    }),
    "google/gemini-nano-banana-3": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.nanoBanana3;
    }),
    "bytedance-seed/seedream-5-5": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.seedream55;
    }),
    "recraft/recraft-v4.1-vector": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.recraft41Vector;
    }),
    "alibaba/qwen-image-3/text-to-image": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.qwenImage3;
    }),
    "black-forest-labs/flux-3-1-image": t(($) => {
      return $.settings.paidTools.imageModel.modelDescriptions.flux31Image;
    }),
  };
}

function ImageModelOption({
  model,
  label,
  vendor,
  description,
  restricted,
}: {
  readonly model: ImageModel;
  readonly label: string;
  readonly vendor: ImageModelLogoVendor;
  readonly description: string | undefined;
  readonly restricted: boolean;
}) {
  const tier = IMAGE_MODEL_PRICE_TIER[model];

  return (
    <SelectItem
      value={model}
      label={description ? label : undefined}
      aria-description={description}
      className="*:min-w-0 *:flex-1"
    >
      <span className="flex min-w-0 items-center gap-2">
        <ImageModelLogo vendor={vendor} />
        <span className="min-w-0">
          <span
            className={
              description
                ? "flex min-w-0 items-center gap-2 leading-4"
                : "flex min-w-0 items-center gap-2"
            }
          >
            <span className="truncate">{label}</span>
            {restricted && <ProBadge />}
          </span>
          {description && (
            <span
              aria-hidden="true"
              className="block truncate text-xs text-muted-foreground"
            >
              {description}
            </span>
          )}
        </span>
        <span
          className="ml-auto shrink-0 pl-4 text-xs font-medium text-muted-foreground"
          aria-description={getMediaModelPriceTierLabel(tier)}
        >
          {tier}
        </span>
      </span>
    </SelectItem>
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
  const descriptions = useImageModelDescriptions();
  const showDescriptions =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ImageModelDescriptions
    ] ?? false;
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
  const current =
    preferred && isRestricted(preferred) ? DEFAULT_IMAGE_MODEL : preferred;
  const options = imageModelOptions(current);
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
            // A narrow composer gives the task's line to its parameters, so the
            // name truncates only when that line runs out; inline at the width
            // rule it keeps its 160px cap. Narrow sides of 6px let GPT Image 2
            // sit beside the actions from the composer-task-inline width.
            composer
              ? "h-8 w-auto min-w-0 max-w-none gap-1 border-transparent bg-transparent px-1.5 text-xs text-muted-foreground hover:bg-state-hover [&>[data-slot=select-icon]>svg]:size-3 composer-wide:max-w-40 composer-wide:px-2"
              : trigger?.className
          }
        >
          {trigger?.leadingIcon}
          <SelectValue>
            {current &&
              (composer ? (
                // Beside the actions a long name ends in an ellipsis at the
                // character, so it fills the room the line leaves. Its own
                // block carries the ellipsis, independent of how an engine
                // treats the clamped value box. Inline at the width rule, the
                // value clamps as before.
                <span className="block truncate composer-wide:inline composer-wide:whitespace-normal">
                  {imageModelLabel(current)}
                </span>
              ) : (
                imageModelLabel(current)
              ))}
          </SelectValue>
        </SelectTrigger>
        <SelectContent
          className="w-max min-w-[max(18rem,var(--anchor-width))] max-w-[min(24rem,calc(100vw-2rem))]"
          side={composer ? "top" : "bottom"}
          align={composer ? "start" : "center"}
        >
          {options.map(({ value, label: modelLabel, vendor }) => {
            return (
              <ImageModelOption
                key={value}
                model={value}
                label={modelLabel}
                vendor={vendor}
                description={showDescriptions ? descriptions[value] : undefined}
                restricted={isRestricted(value)}
              />
            );
          })}
        </SelectContent>
      </Select>
      <ImageModelUpgradeDialog signals={upgrade} />
    </>
  );
}
