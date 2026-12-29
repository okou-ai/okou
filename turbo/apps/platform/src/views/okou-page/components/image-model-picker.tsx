import { Drawer as DrawerPrimitive } from "@base-ui/react/drawer";
import { Check, ChevronDown, PowerOff, Sparkles } from "lucide-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn, PopoverItem } from "@okouai/ui";
import { ComposerImageDrawer } from "../composer-image-drawer.tsx";
import type { Select as SelectPrimitive } from "@base-ui/react/select";
import {
  IMAGE_MODEL_PRICE_TIER,
  isImageModelRestrictedForPlan,
} from "@okouai/api-contracts/contracts/image-model-price-tiers";
import { imageModelPickerOptions } from "@okouai/api-contracts/contracts/image-models";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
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
import { useTranslation } from "react-i18next";
import { featureSwitches$ } from "../../../signals/external/feature-switch.ts";
import { billingStatusAsync$ } from "../../../signals/okou-page/billing.ts";
import type { ImageModelUpgradeDialogSignals } from "../../../signals/okou-page/image-model-picker.ts";
import {
  openSettingsBillingPlans$,
  openSettingsBillingPlansDialog$,
} from "../../../signals/okou-page/settings/settings-dialog.ts";
import { isOrgAdmin$ } from "../../../signals/org.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../../signals/utils.ts";
import { ImageModelLogo } from "./image-model-logo.tsx";
import { ProBadge } from "./model-provider-picker.tsx";
import { getMediaModelPriceTierLabel } from "./settings/provider-ui-config.ts";

function imageModelLabel(model: ImageModel) {
  return IMAGE_MODEL_CONFIGS[model].label;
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
      <DialogContent maxWidth="sm">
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

function useImageModelOptions(current: ImageModel | null, enabled: boolean) {
  const { t } = useTranslation();
  const descriptions: Partial<Record<ImageModel, string>> = enabled
    ? {
        "openai/gpt-image-2.6-sunburst": t(($) => {
          return $.settings.paidTools.imageModel.gptImage;
        }),
        "google/gemini-nano-banana-3": t(($) => {
          return $.settings.paidTools.imageModel.nanoBanana;
        }),
        "bytedance-seed/seedream-5-5": t(($) => {
          return $.settings.paidTools.imageModel.seedream;
        }),
        "recraft/recraft-v4.1-vector": t(($) => {
          return $.settings.paidTools.imageModel.recraft;
        }),
        "alibaba/qwen-image-3/text-to-image": t(($) => {
          return $.settings.paidTools.imageModel.qwen;
        }),
        "black-forest-labs/flux-3-1-image": t(($) => {
          return $.settings.paidTools.imageModel.flux;
        }),
      }
    : {};
  return imageModelPickerOptions(current).map((option) => {
    return {
      ...option,
      description: descriptions[option.value],
    };
  });
}

function ImageModelOption({
  option,
  restricted,
  drawer,
}: {
  readonly option: ReturnType<typeof useImageModelOptions>[number];
  readonly restricted: boolean;
  readonly drawer?: { selected: boolean; choose: () => void };
}) {
  const { value: model, label, vendor, description } = option;
  const tier = IMAGE_MODEL_PRICE_TIER[model];

  const content = (
    <span
      className={cn(
        "flex min-w-0 flex-1 items-center",
        description ? "min-h-11 gap-3" : "gap-2",
      )}
    >
      <ImageModelLogo vendor={vendor} />
      <span className="min-w-0">
        <span
          className={cn(
            "flex min-w-0 items-center gap-2",
            description && "flex-wrap gap-y-0.5",
          )}
        >
          <span
            className={
              description ? "whitespace-normal font-medium" : "truncate"
            }
          >
            {label}
          </span>
          {restricted && <ProBadge />}
        </span>
        {description && (
          <span className="mt-1 block whitespace-normal text-xs text-muted-foreground">
            {description}
          </span>
        )}
      </span>
      <span
        className={cn(
          "ml-auto shrink-0 text-xs font-medium text-muted-foreground",
          description ? "pl-1" : "pl-4",
        )}
        aria-description={getMediaModelPriceTierLabel(tier)}
      >
        {tier}
      </span>
    </span>
  );
  if (drawer) {
    return (
      <DrawerPrimitive.Close
        render={
          <PopoverItem className="min-h-12 text-sm aria-pressed:bg-state-selected" />
        }
        aria-pressed={drawer.selected}
        onClick={drawer.choose}
      >
        {content}
        <Check aria-hidden className={cn(!drawer.selected && "invisible")} />
      </DrawerPrimitive.Close>
    );
  }
  return (
    <SelectItem value={model} className="*:min-w-0 *:flex-1">
      {content}
    </SelectItem>
  );
}

function useImageModelUpgrade(
  setShowUpgrade: (open: boolean) => void,
  composer: boolean,
) {
  const admin = useLoadable(isOrgAdmin$);
  const openBillingPlans = useSet(openSettingsBillingPlans$);
  const openBillingPlansDialog = useSet(openSettingsBillingPlansDialog$);
  const viewSignal = useViewSignal();
  return () => {
    if (admin.state === "hasData" && admin.data) {
      if (composer) {
        detach(
          openBillingPlansDialog("model_selection", viewSignal),
          Reason.DomCallback,
        );
      } else {
        openBillingPlans("model_selection");
      }
    } else {
      setShowUpgrade(true);
    }
  };
}

function ImageModelOffContent({
  label,
  description,
  nativeFallback,
}: {
  readonly label: string;
  readonly description: string;
  readonly nativeFallback: boolean;
}) {
  const Icon = nativeFallback ? Sparkles : PowerOff;
  return (
    <span className="flex min-h-11 min-w-0 flex-1 items-center gap-3">
      <Icon
        className="size-4 shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span className="min-w-0">
        <span className="block whitespace-normal font-medium">{label}</span>
        <span className="mt-1 block whitespace-normal text-xs text-muted-foreground">
          {description}
        </span>
      </span>
    </span>
  );
}

// Both the phone drawer and a desktop select in a split pane can have
// only enough room for the vendor mark. Keep the full value on the trigger.
function ComposerImageModelValue({
  options,
  current,
  valueLabel,
}: {
  readonly options: ReturnType<typeof useImageModelOptions>;
  readonly current: ImageModel | null;
  readonly valueLabel: string | null;
}) {
  const vendor = options.find((option) => {
    return option.value === current;
  })?.vendor;
  return (
    <>
      {vendor && (
        <span className="@min-[10rem]/task:hidden">
          <ImageModelLogo vendor={vendor} />
        </span>
      )}
      {/* Keep whole words on the first line, including the version before
          a trailing qualifier like "Sunburst". */}
      <span
        className={cn(
          "block h-4 min-w-0 overflow-hidden whitespace-normal text-left leading-4",
          vendor && "hidden @min-[10rem]/task:block",
        )}
      >
        {valueLabel}
      </span>
    </>
  );
}

function ImageModelDrawer({
  label,
  offLabel,
  offDescription,
  nativeFallback,
  options,
  current,
  off,
  unavailable,
  isRestricted,
  onSelect,
}: {
  readonly label: string;
  readonly offLabel: string;
  readonly offDescription?: string;
  readonly nativeFallback: boolean;
  readonly options: ReturnType<typeof useImageModelOptions>;
  readonly current: ImageModel | null;
  readonly off: boolean;
  readonly unavailable: boolean;
  readonly isRestricted: (model: ImageModel) => boolean;
  readonly onSelect: (value: ImageModel | "off") => void;
}) {
  const valueLabel = off ? offLabel : current && imageModelLabel(current);
  return (
    <ComposerImageDrawer
      label={label}
      trigger={
        <button
          type="button"
          disabled={unavailable}
          aria-label={label}
          aria-description={valueLabel ?? undefined}
          className="flex h-8 min-w-6 items-center justify-center gap-1 border-l border-control-border px-1.5 text-xs text-muted-foreground hover:bg-state-hover data-popup-open:bg-state-hover disabled:opacity-50 @max-[11rem]/task:px-1 task-wide:rounded-lg task-wide:border-transparent task-wide:px-2"
        >
          <ComposerImageModelValue
            options={options}
            current={off ? null : current}
            valueLabel={valueLabel}
          />
          <ChevronDown
            aria-hidden
            className="hidden size-3 shrink-0 opacity-70 task-wide:block"
          />
        </button>
      }
    >
      <div className="min-h-0 overflow-y-auto">
        {options.map((option) => {
          return (
            <ImageModelOption
              key={option.value}
              option={option}
              restricted={isRestricted(option.value)}
              drawer={{
                selected: !off && option.value === current,
                choose: () => {
                  onSelect(option.value);
                },
              }}
            />
          );
        })}
        <div className="mt-1 border-t border-divider pt-1">
          <DrawerPrimitive.Close
            render={
              <PopoverItem className="min-h-12 text-sm aria-pressed:bg-state-selected" />
            }
            aria-pressed={off}
            onClick={() => {
              onSelect("off");
            }}
          >
            {offDescription ? (
              <>
                <ImageModelOffContent
                  label={offLabel}
                  description={offDescription}
                  nativeFallback={nativeFallback}
                />
                <Check aria-hidden className={cn(!off && "invisible")} />
              </>
            ) : (
              <>
                <PowerOff aria-hidden />
                {offLabel}
                {off && <Check aria-hidden className="ml-auto" />}
              </>
            )}
          </DrawerPrimitive.Close>
        </div>
      </div>
    </ComposerImageDrawer>
  );
}

interface ImageModelPickerProps {
  readonly composer?: {
    readonly mobile: boolean;
    readonly off: boolean;
    readonly nativeFallback?: boolean;
    readonly onTurnOff: () => void;
  };
  readonly preferred: ImageModel | null;
  readonly label: string;
  readonly disabled: boolean;
  readonly onSelect: (model: ImageModel) => void;
  readonly upgrade: ImageModelUpgradeDialogSignals;
}

function useImageModelSelection({
  composer,
  preferred,
  disabled,
  onSelect,
  upgrade,
}: ImageModelPickerProps) {
  const billing = useLoadable(billingStatusAsync$);
  const setUpgrading = useSet(upgrade.setOpen$);
  const showUpgrade = useImageModelUpgrade(setUpgrading, Boolean(composer));
  const planKey = billing.state === "hasData" ? billing.data.planKey : null;
  const isRestricted = (model: ImageModel) => {
    return isImageModelRestrictedForPlan(model, planKey);
  };
  const current =
    preferred && isRestricted(preferred) ? DEFAULT_IMAGE_MODEL : preferred;
  const unavailable =
    disabled || current === null || billing.state !== "hasData";
  const handleChange = (
    value: string | null,
    details?: SelectPrimitive.Root.ChangeEventDetails,
  ) => {
    if (composer && value === "off" && !unavailable) {
      if (!composer.off) {
        composer.onTurnOff();
      }
      return;
    }
    const model = value === null ? undefined : resolveImageModel(value);
    if (!model || unavailable) {
      details?.cancel();
      return;
    }
    if (
      !composer?.off &&
      model === current &&
      (details?.reason === "none" || current !== preferred || composer)
    ) {
      return;
    }
    if (isRestricted(model)) {
      showUpgrade();
      return;
    }
    onSelect(model);
  };
  return { current, unavailable, isRestricted, handleChange, setUpgrading };
}

function useImageModelOffCopy(
  showNativeCopy: boolean,
  nativeFallback: boolean,
) {
  const { t } = useTranslation();
  if (!showNativeCopy) {
    return {
      label: t(($) => {
        return $.remoteDevices.off;
      }),
      description: undefined,
    };
  }
  if (nativeFallback) {
    return {
      label: t(($) => {
        return $.settings.paidTools.imageModel.modelNative;
      }),
      description: t(($) => {
        return $.settings.paidTools.imageModel.modelNativeDescription;
      }),
    };
  }
  return {
    label: t(($) => {
      return $.settings.paidTools.imageModel.off;
    }),
    description: t(($) => {
      return $.settings.paidTools.imageModel.offDescription;
    }),
  };
}

function ImageModelOffSelectItem({
  label,
  description,
  nativeFallback,
}: {
  readonly label: string;
  readonly description?: string;
  readonly nativeFallback: boolean;
}) {
  if (!description) {
    return <SelectItem value="off">{label}</SelectItem>;
  }
  return (
    <>
      <div className="my-1 border-t border-divider" />
      <SelectItem value="off" className="*:min-w-0 *:flex-1">
        <ImageModelOffContent
          label={label}
          description={description}
          nativeFallback={nativeFallback}
        />
      </SelectItem>
    </>
  );
}

function ImageModelSelect({
  composer,
  label,
  offCopy,
  nativeFallback,
  options,
  current,
  unavailable,
  upgrading,
  wideMenu,
  isRestricted,
  onSelect,
}: {
  readonly composer?: NonNullable<ImageModelPickerProps["composer"]>;
  readonly label: string;
  readonly offCopy: { readonly label: string; readonly description?: string };
  readonly nativeFallback: boolean;
  readonly options: ReturnType<typeof useImageModelOptions>;
  readonly current: ImageModel | null;
  readonly unavailable: boolean;
  readonly upgrading: boolean;
  readonly wideMenu: boolean;
  readonly isRestricted: (model: ImageModel) => boolean;
  readonly onSelect: (
    value: string | null,
    details?: SelectPrimitive.Root.ChangeEventDetails,
  ) => void;
}) {
  const valueLabel = composer?.off
    ? offCopy.label
    : current && imageModelLabel(current);
  return (
    <Select
      items={
        composer
          ? [...options, { value: "off", label: offCopy.label }]
          : options
      }
      value={composer?.off ? "off" : current}
      disabled={unavailable}
      onValueChange={onSelect}
    >
      <SelectTrigger
        aria-label={label}
        variant={composer ? "default" : "neutral"}
        aria-description={composer ? (valueLabel ?? undefined) : undefined}
        className={
          composer
            ? "h-8 w-auto min-w-6 max-w-none justify-center gap-1 rounded-none border-transparent border-l-control-border bg-transparent px-1.5 text-xs text-muted-foreground hover:bg-state-hover @max-[11rem]/task:px-1 task-wide:rounded-lg task-wide:border-l-transparent task-wide:px-2 @max-[22rem]/task:[&>[data-slot=select-icon]]:hidden [&>[data-slot=select-icon]>svg]:size-3"
            : undefined
        }
      >
        <SelectValue
          className={composer ? "flex min-w-0 justify-center" : undefined}
        >
          {composer ? (
            <ComposerImageModelValue
              options={options}
              current={composer.off ? null : current}
              valueLabel={valueLabel}
            />
          ) : (
            valueLabel
          )}
        </SelectValue>
      </SelectTrigger>
      {/* Select keeps hidden options for typeahead. Unmount the list while
          Dialog owns the interaction so an option cannot become its return target. */}
      {!upgrading && (
        <SelectContent
          className={cn(
            "w-max min-w-[max(18rem,var(--anchor-width))] max-w-[min(24rem,calc(100vw-2rem))]",
            wideMenu &&
              "max-h-[min(28rem,var(--available-height))] sm:min-w-[max(22rem,var(--anchor-width))]",
          )}
          side={composer ? "top" : "bottom"}
          align={composer ? "start" : "center"}
        >
          {options.map((option) => {
            return (
              <ImageModelOption
                key={option.value}
                option={option}
                restricted={isRestricted(option.value)}
              />
            );
          })}
          {composer && (
            <ImageModelOffSelectItem
              label={offCopy.label}
              description={offCopy.description}
              nativeFallback={nativeFallback}
            />
          )}
        </SelectContent>
      )}
    </Select>
  );
}

export function ImageModelPicker(props: ImageModelPickerProps) {
  const { composer, label, upgrade } = props;
  const { current, unavailable, isRestricted, handleChange, setUpgrading } =
    useImageModelSelection(props);
  const upgrading = useGet(upgrade.open$);
  const features = useLastResolved(featureSwitches$);
  const showGuidance = features?.[FeatureSwitchKey.ImageModelGuidance] === true;
  const showNativeCopy =
    features?.[FeatureSwitchKey.ImageGenerationNativeCopy] === true;
  const nativeFallback = composer?.nativeFallback === true;
  const offCopy = useImageModelOffCopy(showNativeCopy, nativeFallback);
  const options = useImageModelOptions(current, showGuidance);
  return (
    <>
      {composer?.mobile ? (
        <ImageModelDrawer
          label={label}
          offLabel={offCopy.label}
          offDescription={offCopy.description}
          nativeFallback={nativeFallback}
          options={options}
          current={current}
          off={composer.off}
          unavailable={unavailable}
          isRestricted={isRestricted}
          onSelect={handleChange}
        />
      ) : (
        <ImageModelSelect
          composer={composer}
          label={label}
          offCopy={offCopy}
          nativeFallback={nativeFallback}
          options={options}
          current={current}
          unavailable={unavailable}
          upgrading={upgrading}
          wideMenu={showGuidance || (Boolean(composer) && showNativeCopy)}
          isRestricted={isRestricted}
          onSelect={handleChange}
        />
      )}
      <ImageModelUpgradeDialog open={upgrading} onOpenChange={setUpgrading} />
    </>
  );
}
