import type { ReactNode } from "react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { ArrowRight, Gift } from "lucide-react";
import { Button, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { ComposerTemplateRail } from "./composer-task-chips.tsx";
import { websitePreview } from "./composer-template-catalog.ts";
import { SearchField } from "./search-field.tsx";
import { TemplateSearchEmpty } from "./template-category-filter.tsx";
import { matchesTemplateQuery } from "./template-search.ts";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";

const holidayBanner = platformStaticAssetUrl(
  "views/okou-page/assets/holiday-templates-efae0d418112.webp",
);

export function useHolidayTemplates() {
  return (
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.HolidayTemplates] ===
    true
  );
}

export function HolidayTemplateEntry({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const openHolidayTemplates = useSet(
    signals.taskChips.home.openHolidayTemplates$,
  );
  return (
    <Button
      type="button"
      variant="quiet"
      size="xs"
      className="pointer-events-auto max-w-full gap-1.5 rounded-full bg-emerald-500/10 text-emerald-800 hover:bg-emerald-500/20 hover:text-emerald-900 dark:text-emerald-300 dark:hover:text-emerald-200"
      onClick={() => {
        openHolidayTemplates();
      }}
    >
      <Gift aria-hidden className="text-red-600 dark:text-red-400" />
      <span className="truncate">
        {t(($) => {
          return $.chat.holidayTemplates.title;
        })}
      </span>
      <ArrowRight aria-hidden />
    </Button>
  );
}

export function HolidayTemplatePage({
  signals,
  closeButton,
}: {
  readonly signals: ComposerSignals;
  readonly closeButton: ReactNode;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.chat.holidayTemplates.title;
  });
  const query = useGet(signals.taskChips.home.templateQuery$);
  const setQuery = useSet(signals.taskChips.home.templateQuery$);
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const websites = (catalog?.websites ?? []).filter((item) => {
    return item.slug.startsWith("holiday-");
  });
  const previews = websites
    .filter((item) => {
      return matchesTemplateQuery(query, item.title, [
        item.description,
        item.slug,
      ]);
    })
    .map(websitePreview);

  return (
    <section
      aria-label={title}
      aria-busy={isLoading || undefined}
      className="flex min-w-0 flex-col gap-4 pb-16 pt-3 motion-safe:animate-template-page-in"
    >
      <div className="relative isolate flex aspect-[3.5] items-center overflow-hidden rounded-surface bg-sky-100 px-[5%] py-3 @lg:aspect-[4.24]">
        <img
          alt=""
          className="absolute inset-0 -z-10 size-full object-cover object-right"
          src={holidayBanner}
        />
        <h2 className="max-w-[60%] text-balance text-[clamp(1rem,5.3cqw,3rem)] font-semibold leading-tight tracking-tight text-emerald-950">
          {title}
        </h2>
      </div>
      <div className="sticky top-0 z-30 flex items-center justify-between gap-2 bg-background py-1">
        <h3
          className={cn(
            "truncate text-base font-medium",
            websites.length > 0 && "@max-lg:hidden",
          )}
        >
          {t(($) => {
            return $.chat.taskChips.shelf.website;
          })}
        </h3>
        {websites.length > 0 ? (
          <SearchField
            className="ml-auto flex-1 @sm:max-w-56"
            label={t(($) => {
              return $.chat.templates.search;
            })}
            value={query}
            onChange={setQuery}
          />
        ) : null}
        {closeButton}
      </div>
      {isLoading || previews.length > 0 ? (
        <ComposerTemplateRail
          page
          task="website"
          signals={signals}
          templates={[]}
          previews={previews}
          isLoading={isLoading}
        />
      ) : catalog === null ? (
        <TemplateSearchEmpty
          message={t(($) => {
            return $.templates.loadFailed;
          })}
        />
      ) : websites.length > 0 ? (
        <TemplateSearchEmpty />
      ) : (
        <TemplateSearchEmpty
          message={t(($) => {
            return $.chat.holidayTemplates.empty;
          })}
        />
      )}
    </section>
  );
}
