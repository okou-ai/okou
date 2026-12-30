import {
  Button,
  cn,
  LoadErrorRow,
  Skeleton,
  surfaceVariants,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Switch } from "@okouai/ui/components/ui/switch";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { dataRouterFamilyText } from "@okouai/api-contracts/contracts/data-router-tools";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { reloadPaidToolsCatalog$ } from "../../../../../signals/okou-page/settings/paid-tools-catalog.ts";
import {
  paidToolsSettings$,
  type DataFamilySettings,
  type ImageModelSettings,
  type PaidToolsSettings,
  type PaidToolSettings,
} from "../../../../../signals/okou-page/settings/paid-tools.ts";
import {
  setSettingsActiveSection$,
  settingsActionSignal$,
} from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { getToolCapabilityIcon } from "../../../../components/tool-capability-icons.ts";
import { ImageModelPicker } from "../../image-model-picker.tsx";
import { connectorCatalogIcon, ConnectorIcon } from "../connector-icons.tsx";
import { getToolPlatforms, PAID_TOOL_GROUPS } from "./paid-tool-groups.ts";

type ToolSettings = PaidToolSettings | DataFamilySettings;

function useToolToggle(tool: ToolSettings) {
  const enabled = useLastLoadable(tool.enabled$);
  // One tracker per direction. The save that is running names the position the
  // member chose, so the switch shows it before the stored state confirms it.
  const [turningOn, turnOn] = useLoadableSet(tool.update$);
  const [turningOff, turnOff] = useLoadableSet(tool.update$);
  const signal = useGet(settingsActionSignal$);
  const stored = enabled.state === "hasData" && enabled.data;
  const saving =
    turningOn.state === "loading" || turningOff.state === "loading";
  return {
    stored,
    checked: saving ? turningOn.state === "loading" : stored,
    disabled: enabled.state !== "hasData" || !signal || signal.aborted,
    saving,
    // A failed choice stops mattering once the tool reaches that position.
    failed: (stored ? turningOff : turningOn).state === "hasError",
    toggle: (checked: boolean) => {
      if (signal) {
        detach(
          checked ? turnOn(true, signal) : turnOff(false, signal),
          Reason.DomCallback,
        );
      }
    },
  };
}

type ToolToggle = ReturnType<typeof useToolToggle>;

/**
 * One line per tool on a wide frame: name, description, what it works with,
 * switch. A narrower frame moves the description under the name, and a phone
 * also moves anything wider than one mark onto its own line.
 */
const ROW =
  "grid grid-cols-[minmax(0,1fr)_auto_auto] items-center gap-x-3 border-t border-t-divider/50 py-3 @lg/tools:grid-cols-[minmax(0,1fr)_12rem_auto] @3xl/tools:min-h-11 @3xl/tools:grid-cols-[13.5rem_minmax(0,1fr)_12rem_auto] @3xl/tools:py-1";
const ROW_NAME = "col-start-1 row-start-1 flex min-w-0 items-center gap-2.5";
const ROW_DESCRIPTION =
  "col-start-1 row-start-2 mt-0.5 min-w-0 pl-7.5 text-[13px] @3xl/tools:col-start-2 @3xl/tools:row-start-1 @3xl/tools:mt-0 @3xl/tools:pl-0";
const ROW_DETAIL =
  "flex min-w-0 @lg/tools:col-start-2 @lg/tools:row-span-2 @lg/tools:row-start-1 @lg/tools:mt-0 @lg/tools:pl-0 @3xl/tools:col-start-3 @3xl/tools:row-span-1";
const ROW_DETAIL_BESIDE = "col-start-2 row-start-1";
const ROW_DETAIL_BELOW = "col-start-1 row-start-3 pl-7.5";
const ROW_SWITCH =
  "col-start-3 row-start-1 flex @lg/tools:row-span-2 @3xl/tools:col-start-4 @3xl/tools:row-span-1";

function ToolRow({
  tool,
  toggle,
  title,
  description,
  saving = toggle.saving,
  error,
  detail,
}: {
  readonly tool: ToolSettings;
  readonly toggle: ToolToggle;
  readonly title: string;
  readonly description: string;
  readonly saving?: boolean;
  readonly error?: string;
  readonly detail?: ReactNode;
}) {
  const { t } = useTranslation();
  const Icon = getToolCapabilityIcon(tool.toolId);
  const off = !toggle.checked;
  const failure = toggle.failed
    ? t(($) => {
        return $.settings.paidTools.saveError;
      })
    : error;
  return (
    <li className={ROW}>
      <div className={ROW_NAME}>
        <span className="flex size-5 shrink-0 items-center justify-center">
          <Icon
            size={18}
            aria-hidden
            className={cn("text-muted-foreground", off && "opacity-50")}
          />
        </span>
        <span
          className={cn(
            "min-w-0 text-sm font-medium",
            off ? "text-muted-foreground" : "text-foreground",
          )}
        >
          {title}
        </span>
      </div>
      <div className={ROW_DESCRIPTION}>
        {/* The failure takes the description's place, so no row changes height. */}
        {failure ? (
          <p role="alert" className="text-destructive">
            {failure}
          </p>
        ) : (
          <p className={cn("text-muted-foreground", off && "opacity-80")}>
            {description}
          </p>
        )}
        {saving && (
          <span role="status" className="sr-only">
            {t(($) => {
              return $.settings.paidTools.saving;
            })}
          </span>
        )}
      </div>
      {detail}
      <div className={ROW_SWITCH}>
        <Switch
          size="compact"
          aria-label={title}
          checked={toggle.checked}
          disabled={toggle.disabled}
          readOnly={toggle.saving}
          onCheckedChange={toggle.toggle}
        />
      </div>
    </li>
  );
}

function PlatformMarks({
  toolId,
  off,
}: {
  readonly toolId: string;
  readonly off: boolean;
}) {
  const { t } = useTranslation();
  const platforms = getToolPlatforms(toolId);
  if (!platforms) {
    return null;
  }
  const names = platforms.names.join(", ");
  const single = platforms.marks.length === 1;
  const more = platforms.names.length - platforms.marks.length;
  return (
    <div
      className={cn(
        ROW_DETAIL,
        single ? ROW_DETAIL_BESIDE : cn(ROW_DETAIL_BELOW, "mt-2"),
      )}
    >
      <Tooltip>
        <TooltipTrigger
          render={
            <span
              role="img"
              tabIndex={0}
              aria-label={t(
                ($) => {
                  return $.settings.paidTools.covers;
                },
                { platforms: names },
              )}
            />
          }
          className={cn(
            "inline-flex h-5 items-center gap-2 rounded outline-none focus-visible:ring-2 focus-visible:ring-ring",
            off && "opacity-40 grayscale",
          )}
        >
          {platforms.marks.map((slug) => {
            return (
              <ConnectorIcon
                key={slug}
                icon={connectorCatalogIcon(slug)}
                size={16}
              />
            );
          })}
          {!single && (
            <span className="text-xs text-muted-foreground tabular-nums">
              +{more}
            </span>
          )}
        </TooltipTrigger>
        <TooltipContent className="max-w-64">{names}</TooltipContent>
      </Tooltip>
    </div>
  );
}

function WebSearchRow({ tool }: { readonly tool: PaidToolSettings }) {
  const { t } = useTranslation();
  const toggle = useToolToggle(tool);
  return (
    <ToolRow
      tool={tool}
      toggle={toggle}
      title={t(($) => {
        return $.settings.paidTools.tools["web-search"].name;
      })}
      description={t(($) => {
        return toggle.checked
          ? $.settings.paidTools.tools["web-search"].description
          : $.settings.paidTools.tools["web-search"].offDescription;
      })}
    />
  );
}

/** Router owns family text; the App only selects the current locale. */
function DataFamilyRow({ tool }: { readonly tool: DataFamilySettings }) {
  const { i18n } = useTranslation();
  const toggle = useToolToggle(tool);
  const locale = i18n.resolvedLanguage ?? i18n.language;
  return (
    <ToolRow
      tool={tool}
      toggle={toggle}
      title={dataRouterFamilyText(tool.family.title, locale, tool.family.id)}
      description={dataRouterFamilyText(
        tool.family.description,
        locale,
        tool.family.id,
      )}
      detail={<PlatformMarks toolId={tool.toolId} off={!toggle.checked} />}
    />
  );
}

function ImageGenerationRow({
  tool,
  imageModel,
}: {
  readonly tool: PaidToolSettings;
  readonly imageModel: ImageModelSettings;
}) {
  const { t } = useTranslation();
  const toggle = useToolToggle(tool);
  const selected = useLastLoadable(imageModel.selected$);
  const draft = useGet(imageModel.draft$);
  const [save, update] = useLoadableSet(imageModel.update$);
  const signal = useGet(settingsActionSignal$);
  const saving = save.state === "loading";
  // The unsaved choice stays visible independently of the request lifecycle.
  // A successful save reconciles it with the stored preference.
  const preferred =
    draft ?? (selected.state === "hasData" ? selected.data : null);
  const failed = save.state === "hasError" && Boolean(draft);
  const selectModel = (model: ImageModel) => {
    if (signal) {
      detach(update(model, signal), Reason.DomCallback);
    }
  };
  return (
    <ToolRow
      tool={tool}
      toggle={toggle}
      title={t(($) => {
        return $.settings.paidTools.tools["image-generation"].name;
      })}
      description={t(($) => {
        return toggle.checked
          ? $.settings.paidTools.tools["image-generation"].description
          : $.settings.paidTools.tools["image-generation"].offDescription;
      })}
      saving={toggle.saving || saving}
      error={
        failed
          ? t(($) => {
              return $.settings.paidTools.imageModel.saveError;
            })
          : undefined
      }
      detail={
        // The trigger's own inset hangs outside the column, so its mark lines
        // up with the platform marks below it.
        <div className={cn(ROW_DETAIL, ROW_DETAIL_BELOW, "mt-1")}>
          <div className="-ml-2 flex min-w-0">
            <ImageModelPicker
              preferred={preferred}
              label={t(($) => {
                return $.settings.paidTools.imageModel.label;
              })}
              disabled={!toggle.stored || saving || !signal || signal.aborted}
              onSelect={selectModel}
              upgrade={imageModel.upgrade}
            />
          </div>
        </div>
      }
    />
  );
}

function ToolRowSkeleton({ short }: { readonly short: boolean }) {
  return (
    <li aria-hidden className={ROW}>
      <div className={ROW_NAME}>
        <Skeleton className="size-5 shrink-0" />
        <Skeleton className={cn("h-3.5", short ? "w-28" : "w-36")} />
      </div>
      <div className={cn(ROW_DESCRIPTION, "flex h-5 items-center")}>
        <Skeleton className={cn("h-3 max-w-full", short ? "w-56" : "w-44")} />
      </div>
      <div className={ROW_SWITCH}>
        <Skeleton className="h-5 w-9 rounded-full" />
      </div>
    </li>
  );
}

function ToolGroup({
  id,
  children,
}: {
  // Spelled out so translation extraction finds every heading.
  readonly id: "everyday" | "customers" | "marketing" | "more";
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const headingId = `paid-tools-${id}`;
  return (
    <div className="group/tools">
      <h3
        id={headingId}
        className="flex h-12 items-end pb-2 text-xs font-normal text-muted-foreground group-first/tools:h-9 group-first/tools:items-center group-first/tools:pb-0"
      >
        {t(($) => {
          return $.settings.paidTools.groups[id];
        })}
      </h3>
      <ul aria-labelledby={headingId}>{children}</ul>
    </div>
  );
}

/** Every tool in one list. Rows that are still loading hold their place. */
function PaidToolsList({
  settings,
  families,
}: {
  readonly settings: PaidToolsSettings | null;
  /** `null` while Router's catalog loads. */
  readonly families: readonly DataFamilySettings[] | null;
}) {
  const { t } = useTranslation();
  const row = (toolId: string, index: number) => {
    if (settings && toolId === settings.imageGeneration.toolId) {
      return (
        <ImageGenerationRow
          key={toolId}
          tool={settings.imageGeneration}
          imageModel={settings.imageModel}
        />
      );
    }
    if (settings && toolId === settings.webSearch.toolId) {
      return <WebSearchRow key={toolId} tool={settings.webSearch} />;
    }
    if (!families) {
      return <ToolRowSkeleton key={toolId} short={index % 2 === 0} />;
    }
    const family = families.find((tool) => {
      return tool.toolId === toolId;
    });
    return family && <DataFamilyRow key={toolId} tool={family} />;
  };
  // Router can add a family before Settings files it under a group.
  const ungrouped = (families ?? []).filter((tool) => {
    return !PAID_TOOL_GROUPS.some((group) => {
      return group.toolIds.includes(tool.toolId);
    });
  });
  return (
    <div
      className={surfaceVariants({ className: "@container/tools px-5 pb-2" })}
    >
      {PAID_TOOL_GROUPS.map((group) => {
        const rows = group.toolIds.map(row).filter(Boolean);
        return (
          rows.length > 0 && (
            <ToolGroup key={group.id} id={group.id}>
              {rows}
            </ToolGroup>
          )
        );
      })}
      {ungrouped.length > 0 && (
        <ToolGroup id="more">
          {ungrouped.map((tool) => {
            return <DataFamilyRow key={tool.toolId} tool={tool} />;
          })}
        </ToolGroup>
      )}
      {!families && (
        <span role="status" className="sr-only">
          {t(($) => {
            return $.settings.paidTools.loading;
          })}
        </span>
      )}
    </div>
  );
}

function CatalogError() {
  const { t } = useTranslation();
  const reload = useSet(reloadPaidToolsCatalog$);
  return (
    <div
      className={surfaceVariants({
        className: "flex items-center justify-between gap-3 py-2 pl-5 pr-3",
      })}
    >
      <LoadErrorRow
        message={t(($) => {
          return $.settings.paidTools.catalogError;
        })}
      />
      <Button variant="outline" size="sm" onClick={reload}>
        {t(($) => {
          return $.settings.paidTools.retry;
        })}
      </Button>
    </div>
  );
}

function PaidTools({ settings }: { readonly settings: PaidToolsSettings }) {
  const { t } = useTranslation();
  const stored = useLastLoadable(settings.disabledTools$);
  const catalog = useLoadable(settings.dataFamilies$);
  if (stored.state === "hasError") {
    return (
      <LoadErrorRow
        message={t(($) => {
          return $.settings.paidTools.loadError;
        })}
      />
    );
  }
  const loaded = stored.state === "hasData";
  const failed = loaded && catalog.state === "hasError";
  const families = loaded && catalog.state === "hasData" ? catalog.data : null;
  // The list keeps its place in the tree when the catalog settles, so a save
  // that started earlier keeps its row.
  return (
    <div className="flex flex-col gap-3">
      <PaidToolsList
        settings={loaded ? settings : null}
        families={failed ? [] : families}
      />
      {failed && <CatalogError />}
    </div>
  );
}

/** Leads from the page description to what the tools have cost so far. */
export function ToolUsageLink() {
  const { t } = useTranslation();
  const setActiveSection = useSet(setSettingsActiveSection$);
  const signal = useGet(pageSignal$);
  return (
    <button
      type="button"
      className="rounded-sm text-foreground underline decoration-foreground/25 underline-offset-4 outline-none transition-colors hover:decoration-foreground focus-visible:ring-2 focus-visible:ring-ring"
      onClick={() => {
        detach(setActiveSection("usage-records", signal), Reason.DomCallback);
      }}
    >
      {t(($) => {
        return $.settings.paidTools.viewUsage;
      })}
    </button>
  );
}

export function ToolsSection() {
  const { t } = useTranslation();
  const settings = useLoadable(paidToolsSettings$);
  return (
    <section
      aria-label={t(($) => {
        return $.settings.paidTools.title;
      })}
    >
      {settings.state === "hasData" && settings.data ? (
        <PaidTools key={settings.data.key} settings={settings.data} />
      ) : (
        <PaidToolsList settings={null} families={null} />
      )}
    </section>
  );
}
