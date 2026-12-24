import type { ReactNode } from "react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ArrowRight, Gift } from "lucide-react";
import { Button, SegmentControl, SegmentControlItem, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  newYearAsset,
  newYearCards,
  newYearSites,
} from "./new-year-templates.ts";
import {
  HolidayCards,
  holidayAsset,
  christmasCards,
} from "./holiday-cards.tsx";
import { HolidayWebsites } from "./holiday-websites.tsx";
import { SearchField } from "./search-field.tsx";
import { TemplateSearchEmpty } from "./template-category-filter.tsx";
import { matchesTemplateQuery } from "./template-search.ts";
import { BuiltinTemplateError } from "./builtin-template-error.tsx";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";

const gesturePermissions = "camera 'src'; fullscreen 'src'";
const studioSites = [
  { slug: "tree", iframeAllow: gesturePermissions },
  { slug: "train" },
  { slug: "fireworks", iframeAllow: gesturePermissions },
  { slug: "booth", iframeAllow: "camera 'src'" },
  { slug: "aurora" },
  { slug: "together", iframeAllow: "clipboard-write 'src'" },
] as const;

// Each WebP is the first decoded frame of the same clip. Playground calls
// Snow Together "snow" and features a different game in place of Aurora.
function studioPreview(slug: (typeof studioSites)[number]["slug"]) {
  const previewUrl = holidayAsset(`${slug}/index.html`);
  const name = slug === "together" ? "snow" : slug;
  const base =
    slug === "aurora"
      ? platformStaticAssetUrl(
          "views/okou-page/assets/christmas-aurora-9922a8411213/aurora",
        )
      : new URL(
          `/web/assets/christmas/playground-373236ac6646/${name}`,
          previewUrl,
        ).href;
  return {
    previewUrl,
    previewImageUrl: `${base}.webp`,
    previewVideoUrl: `${base}.mp4`,
  };
}

type HolidayMode = "christmas" | "newYear" | "both";

export function useHolidayTemplates(): HolidayMode | undefined {
  const switches = useLastResolved(featureSwitches$);
  const christmas = switches?.[FeatureSwitchKey.HolidayTemplates] === true;
  if (switches?.[FeatureSwitchKey.NewYearTemplates] === true) {
    return christmas ? "both" : "newYear";
  }
  return christmas ? "christmas" : undefined;
}

function useStudioTitle(mode: HolidayMode) {
  const { t } = useTranslation();
  return t(($) => {
    if (mode === "both") {
      return $.chat.holidayTemplates.holidayTitle;
    }
    return mode === "newYear"
      ? $.chat.holidayTemplates.newYearTitle
      : $.chat.holidayTemplates.title;
  });
}

export function HolidayTemplateEntry({
  signals,
  mode,
}: {
  readonly signals: ComposerSignals;
  readonly mode: HolidayMode;
}) {
  const title = useStudioTitle(mode);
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
      <span className="truncate">{title}</span>
      <ArrowRight aria-hidden />
    </Button>
  );
}

function HolidaySeasonControl({
  signals,
  season,
}: {
  readonly signals: ComposerSignals;
  readonly season: Exclude<HolidayMode, "both">;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.holidayTemplates;
    },
    { returnObjects: true },
  );
  const changeSeason = useSet(signals.taskChips.home.changeHolidaySeason$);
  return (
    <SegmentControl<typeof season>
      aria-label={copy.holidayTitle}
      value={season}
      onValueChange={changeSeason}
      className="h-8 @lg:h-9"
    >
      <SegmentControlItem
        value="christmas"
        className="px-2 text-xs @lg:px-3 @lg:text-sm"
      >
        {copy.christmas}
      </SegmentControlItem>
      <SegmentControlItem
        value="newYear"
        className="px-2 text-xs @lg:px-3 @lg:text-sm"
      >
        {copy.newYear}
      </SegmentControlItem>
    </SegmentControl>
  );
}

export function HolidayTemplatePage({
  signals,
  closeButton,
  mode,
}: {
  readonly signals: ComposerSignals;
  readonly mode: HolidayMode;
  readonly closeButton: ReactNode;
}) {
  const { t } = useTranslation();
  const title = useStudioTitle(mode);
  const selected = useGet(signals.taskChips.home.holidaySeason$);
  const season = mode === "both" ? selected : mode;
  const newYear = season === "newYear";
  const asset = newYear ? newYearAsset : holidayAsset;
  const query = useGet(signals.taskChips.home.templateQuery$);
  const setQuery = useSet(signals.taskChips.home.templateQuery$);
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const copy = t(
    ($) => {
      return $.chat.holidayTemplates;
    },
    { returnObjects: true },
  );
  // Keep interactive sites usable before a generation package exists.
  // Catalog websites still carry their registered template selection.
  const websites = (
    newYear
      ? newYearSites.map((site) => {
          return { ...site, ...copy.newYearSites[site.id] };
        })
      : [
          ...studioSites.map((site) => {
            return {
              ...site,
              ...copy[site.slug],
              ...studioPreview(site.slug),
              item: undefined,
            };
          }),
          ...(catalog?.websites ?? [])
            .filter((site) => {
              return site.slug.startsWith("holiday-");
            })
            .map((item) => {
              return { ...item, item, sample: item.description };
            }),
        ]
  ).filter((site) => {
    return matchesTemplateQuery(query, site.title, [
      site.description,
      site.slug,
    ]);
  });
  const designs = (newYear ? newYearCards : christmasCards).filter((design) => {
    return matchesTemplateQuery(query, design.title, [copy[season]]);
  });
  return (
    <section
      aria-label={title}
      aria-busy={(!newYear && isLoading) || undefined}
      className="flex min-w-0 flex-col gap-3 pb-16 pt-3 motion-safe:animate-template-page-in"
    >
      <div
        className={cn(
          "relative isolate flex aspect-[3.5] items-center overflow-hidden rounded-surface px-[5%] py-3 @lg:aspect-[5.6]",
          newYear ? "bg-slate-950 text-white" : "bg-sky-100 text-emerald-950",
          mode === "both" && "min-h-28 @lg:min-h-32",
        )}
      >
        <picture key={season} className="absolute inset-0 -z-10">
          <source media="(min-width: 768px)" srcSet={asset("banner.webp")} />
          <img
            alt=""
            className="size-full object-cover object-right"
            src={asset("compact.webp")}
            onError={(event) => {
              event.currentTarget.hidden = true;
            }}
          />
        </picture>
        <div className="flex max-w-[65%] flex-col items-start gap-2 @lg:gap-3">
          <h2 className="text-balance text-[clamp(1rem,5.2cqw,2.5rem)] font-semibold leading-tight tracking-tight">
            {title}
          </h2>
          {mode === "both" && (
            <HolidaySeasonControl signals={signals} season={season} />
          )}
        </div>
      </div>
      <div className="flex items-center justify-between gap-2 pt-1">
        <h3 className="shrink-0 text-base font-medium @max-sm:hidden">
          {t(($) => {
            return $.chat.taskChips.shelf.website;
          })}
        </h3>
        <SearchField
          className="ml-auto flex-1 @md:max-w-48"
          label={t(($) => {
            return $.chat.templates.search;
          })}
          value={query}
          onChange={setQuery}
        />
        {closeButton}
      </div>
      {!newYear && <BuiltinTemplateError />}
      {websites.length > 0 ? (
        <HolidayWebsites sites={websites} signals={signals} />
      ) : designs.length === 0 && (newYear || catalog !== null) ? (
        <TemplateSearchEmpty />
      ) : null}
      {designs.length > 0 && (
        <HolidayCards signals={signals} designs={designs} newYear={newYear} />
      )}
    </section>
  );
}
