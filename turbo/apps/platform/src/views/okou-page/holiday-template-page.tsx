import type { ReactNode } from "react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ArrowRight, Gift } from "lucide-react";
import { Button } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { HolidayCards, holidayAsset } from "./holiday-cards.tsx";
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
  const websites = [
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
  ].filter((site) => {
    return matchesTemplateQuery(query, site.title, [
      site.description,
      site.slug,
    ]);
  });
  return (
    <section
      aria-label={copy.title}
      aria-busy={isLoading || undefined}
      className="flex min-w-0 flex-col gap-3 pb-16 pt-3 motion-safe:animate-template-page-in"
    >
      <div className="relative isolate flex aspect-[3.5] items-center overflow-hidden rounded-surface bg-sky-100 px-[5%] py-3 @lg:aspect-[5.6]">
        <picture className="absolute inset-0 -z-10">
          <source
            media="(min-width: 768px)"
            srcSet={holidayAsset("banner.webp")}
          />
          <img
            alt=""
            className="size-full object-cover object-right"
            src={holidayAsset("compact.webp")}
            onError={(event) => {
              event.currentTarget.hidden = true;
            }}
          />
        </picture>
        <h2 className="max-w-[65%] text-balance text-[clamp(1rem,5.2cqw,2.5rem)] font-semibold leading-tight tracking-tight text-emerald-950">
          {copy.title}
        </h2>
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
      <BuiltinTemplateError />
      {websites.length > 0 ? (
        <HolidayWebsites sites={websites} signals={signals} />
      ) : catalog !== null ? (
        <TemplateSearchEmpty />
      ) : null}
      <HolidayCards signals={signals} />
    </section>
  );
}
