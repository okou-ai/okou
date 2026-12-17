import { LoadingSkeleton } from "../../../../components/loading-skeleton.tsx";
import { cn, surfaceVariants } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import type { LucideIcon } from "lucide-react";
import { Switch } from "@okouai/ui/components/ui/switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ImageModel } from "@okouai/core/image-model-catalog";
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
import { settingsActionSignal$ } from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { getToolCapabilityIcon } from "../../../../components/tool-capability-icons.ts";
import { ImageModelPicker } from "../../image-model-picker.tsx";
import { ConnectorEntryCard } from "../connector-entry-card.tsx";
import { PreferenceCardRow } from "../preference-card-row.tsx";
import { SettingsSectionHeading } from "../settings-section-heading.tsx";

/** Two-column connector-style cards; off keeps the stacked rows. */
function useToolsSettingsCards(): boolean {
  return (
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ToolsSettingsCards] ===
    true
  );
}

function useToolToggle(tool: PaidToolSettings | DataFamilySettings) {
  const enabled = useLastLoadable(tool.enabled$);
  const [save, update] = useLoadableSet(tool.update$);
  const signal = useGet(settingsActionSignal$);
  const pending = save.state === "loading";
  const toggle = (checked: boolean) => {
    if (signal) {
      detach(update(checked, signal), Reason.DomCallback);
    }
  };
  return {
    checked: enabled.state === "hasData" ? enabled.data : false,
    disabled:
      enabled.state !== "hasData" || pending || !signal || signal.aborted,
    pending,
    failed: save.state === "hasError",
    toggle,
  };
}

interface ToolToggleRowProps {
  readonly tool: PaidToolSettings | DataFamilySettings;
  readonly icon: LucideIcon;
  readonly title: string;
  readonly description: string;
  readonly grouped?: boolean;
}

function ToolSaveStatus({
  pending,
  failed,
  errorText,
  compact = false,
}: {
  readonly pending: boolean;
  readonly failed: boolean;
  readonly errorText?: string;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const textSize = compact ? "text-xs" : "text-sm";
  if (pending) {
    return (
      <p role="status" className={`${textSize} text-muted-foreground`}>
        {t(($) => {
          return $.settings.paidTools.saving;
        })}
      </p>
    );
  }
  if (!failed) {
    return null;
  }
  return (
    <p role="alert" className={`${textSize} text-destructive`}>
      {errorText ??
        t(($) => {
          return $.settings.paidTools.saveError;
        })}
    </p>
  );
}

function ToolToggleRow({
  tool,
  icon: Icon,
  title,
  description,
  grouped = false,
}: ToolToggleRowProps) {
  const cards = useToolsSettingsCards();
  const toggle = useToolToggle(tool);
  const switchControl = (
    <Switch
      size={cards ? "compact" : undefined}
      aria-label={title}
      checked={toggle.checked}
      disabled={toggle.disabled}
      onCheckedChange={toggle.toggle}
    />
  );
  const status = (
    <ToolSaveStatus
      pending={toggle.pending}
      failed={toggle.failed}
      compact={cards}
    />
  );
  if (cards) {
    // Same card as the connector directory; the switch takes the indicator slot.
    return (
      <ConnectorEntryCard
        icon={<Icon size={18} className="text-muted-foreground" />}
        label={title}
        description={description}
        showDescription
        insetDescription
        interactive={false}
        action={null}
        indicator={switchControl}
        footer={toggle.pending || toggle.failed ? status : undefined}
      />
    );
  }
  return (
    <PreferenceCardRow
      icon={Icon}
      grouped={grouped}
      title={title}
      description={description}
      status={status}
    >
      {switchControl}
    </PreferenceCardRow>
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
  const cards = useToolsSettingsCards();
  const families = useLoadable(settings.dataFamilies$);
  if (families.state !== "hasData") {
    const status = (
      <PaidToolsLoadStatus failed={families.state === "hasError"} />
    );
    return cards ? <div className="sm:col-span-2">{status}</div> : status;
  }
  return families.data.map((tool) => {
    return <DataFamilyRow key={tool.toolId} tool={tool} />;
  });
}

/** Shared image model state and change handling for both layouts. */
function useImageModelPicker(
  imageModel: ImageModelSettings,
  toolEnabled: PaidToolSettings["enabled$"],
) {
  const { t } = useTranslation();
  const selected = useLastLoadable(imageModel.selected$);
  const enabled = useLastLoadable(toolEnabled);
  const draft = useGet(imageModel.draft$);
  const [save, update] = useLoadableSet(imageModel.update$);
  const signal = useGet(settingsActionSignal$);
  const label = t(($) => {
    return $.settings.paidTools.imageModel.label;
  });
  const pending = save.state === "loading";
  // The unsaved choice stays visible independently of the request lifecycle.
  // A successful save reconciles it with the stored preference.
  const preferred =
    draft ?? (selected.state === "hasData" ? selected.data : null);
  const submit = (model: ImageModel) => {
    if (signal) {
      detach(update(model, signal), Reason.DomCallback);
    }
  };
  const toolOn = enabled.state === "hasData" && enabled.data;
  const disabled = !toolOn || pending || !signal || signal.aborted;
  const failed = save.state === "hasError" && Boolean(draft);
  const status =
    pending || failed ? (
      <ToolSaveStatus
        pending={pending}
        failed={failed}
        errorText={t(($) => {
          return $.settings.paidTools.imageModel.saveError;
        })}
      />
    ) : null;
  const control = (
    <ImageModelPicker
      preferred={preferred}
      label={label}
      disabled={disabled}
      onSelect={submit}
      upgrade={imageModel.upgrade}
    />
  );
  return { label, control, status };
}

function ImageModelRow({
  imageModel,
  toolEnabled,
}: {
  readonly imageModel: ImageModelSettings;
  readonly toolEnabled: PaidToolSettings["enabled$"];
}) {
  const { t } = useTranslation();
  const picker = useImageModelPicker(imageModel, toolEnabled);
  return (
    <div className="flex flex-col gap-3 bg-card px-4 pb-4 sm:flex-row sm:items-center sm:gap-4 sm:pl-15">
      <div className="flex min-w-0 flex-1 flex-col gap-1">
        <div className="text-sm font-medium text-foreground">
          {picker.label}
        </div>
        <div className="text-sm text-muted-foreground">
          {t(($) => {
            return $.settings.paidTools.imageModel.description;
          })}
        </div>
        {picker.status}
      </div>
      <div className="w-full shrink-0 sm:w-56">{picker.control}</div>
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
    <div className="overflow-hidden rounded-xl border border-surface-border">
      <PaidToolRow tool={tool} grouped />
      <ImageModelRow imageModel={imageModel} toolEnabled={tool.enabled$} />
    </div>
  );
}

/**
 * Cards layout: a full-width row with the text on the left and the standard
 * model select before the switch. Below `sm` the select wraps to its own line.
 * Spacing matches the connector-style cards so the title and description line
 * up with the grid below.
 */
function ImageGenerationCard({
  tool,
  imageModel,
}: {
  readonly tool: PaidToolSettings;
  readonly imageModel: ImageModelSettings;
}) {
  const { t } = useTranslation();
  const toggle = useToolToggle(tool);
  const picker = useImageModelPicker(imageModel, tool.enabled$);
  const hasToggleStatus = toggle.pending || toggle.failed;
  const Icon = getToolCapabilityIcon(tool.toolId);
  const title = t(($) => {
    return $.settings.paidTools.tools[tool.toolId].name;
  });
  return (
    <div
      className={cn(
        surfaceVariants({ interactive: false }),
        "flex flex-col overflow-hidden text-left",
      )}
    >
      <div className="flex flex-wrap items-center gap-x-4 gap-y-3 px-5 py-4">
        <div className="flex min-w-0 flex-1 items-start gap-2.5">
          <span className="flex h-5 w-5 shrink-0 items-center justify-center">
            <Icon size={18} className="text-muted-foreground" />
          </span>
          <div className="flex min-w-0 flex-col gap-2">
            <span className="truncate text-sm font-medium text-foreground">
              {title}
            </span>
            <span className="line-clamp-2 text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.paidTools.tools[tool.toolId].description;
              })}
            </span>
          </div>
        </div>
        <div className="order-last w-full sm:order-none sm:w-56">
          {picker.control}
        </div>
        <Switch
          size="compact"
          aria-label={title}
          checked={toggle.checked}
          disabled={toggle.disabled}
          onCheckedChange={toggle.toggle}
        />
      </div>
      {(hasToggleStatus || picker.status) && (
        <div className="flex flex-col gap-2 border-t border-border/50 px-5 py-3">
          {hasToggleStatus && (
            <ToolSaveStatus
              pending={toggle.pending}
              failed={toggle.failed}
              compact
            />
          )}
          {picker.status}
        </div>
      )}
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

function PaidToolsCards({
  settings,
}: {
  readonly settings: PaidToolsSettings;
}) {
  const loadable = useLastLoadable(settings.disabledTools$);
  if (loadable.state !== "hasData") {
    return <PaidToolsLoadStatus failed={loadable.state === "hasError"} />;
  }
  return (
    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
      {/* The only tool with its own setting gets a full-width row. */}
      <div className="sm:col-span-2">
        <ImageGenerationCard
          tool={settings.imageGeneration}
          imageModel={settings.imageModel}
        />
      </div>
      <PaidToolRow tool={settings.webSearch} />
      <DataFamilyRows settings={settings} />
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
          <div className="flex flex-col gap-3">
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
  const cards = useToolsSettingsCards();
  const settings = useLoadable(paidToolsSettings$);
  if (settings.state !== "hasData" || !settings.data) {
    return <PaidToolsLoadStatus />;
  }
  return cards ? (
    <PaidToolsCards key={settings.data.key} settings={settings.data} />
  ) : (
    <PaidToolsContent key={settings.data.key} settings={settings.data} />
  );
}

export function ToolsSection() {
  const { t } = useTranslation();
  const cards = useToolsSettingsCards();
  const title = t(($) => {
    return $.settings.paidTools.title;
  });
  if (cards) {
    return (
      <section aria-label={title}>
        <PaidToolsSection />
      </section>
    );
  }
  return (
    <section className="flex flex-col gap-3">
      <SettingsSectionHeading title={title} />
      <PaidToolsSection />
    </section>
  );
}
