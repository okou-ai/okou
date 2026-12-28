import type { ReactNode } from "react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ArrowRight } from "lucide-react";
import { Button, SegmentControl, SegmentControlItem, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { holidayRideRef$ } from "../../signals/okou-page/holiday-ride.ts";
import {
  newYearAsset,
  newYearCards,
  newYearSites,
  newYearWebsiteOrder,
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
  { slug: "tinsel" },
  { slug: "together", iframeAllow: "clipboard-write 'src'" },
] as const;

// Each WebP is the first decoded frame of the same clip. Playground calls
// Snow Together "snow" and features a different game in place of Tinsel Mirrors.
function studioPreview(slug: (typeof studioSites)[number]["slug"]) {
  if (slug === "tinsel") {
    const base = platformStaticAssetUrl(
      "views/okou-page/assets/christmas-tinsel-mirrors-cc79cc769dcb",
    );
    return {
      previewUrl: `${base}/index.html`,
      previewImageUrl: `${base}/tinsel.webp`,
      previewVideoUrl: `${base}/tinsel.mp4`,
    };
  }
  const previewUrl = holidayAsset(`${slug}/index.html`);
  const name = slug === "together" ? "snow" : slug;
  const base = new URL(
    `/web/assets/christmas/playground-373236ac6646/${name}`,
    previewUrl,
  ).href;
  return {
    previewUrl,
    previewImageUrl: `${base}.webp`,
    previewVideoUrl: `${base}.mp4`,
  };
}

function buildNewYearWebsites(copy: {
  readonly newYearSites: Record<
    (typeof newYearSites)[number]["id"],
    {
      readonly title: string;
      readonly description: string;
      readonly sample: string;
    }
  >;
  readonly fireworks: {
    readonly title: string;
    readonly description: string;
    readonly sample: string;
  };
  readonly train: {
    readonly title: string;
    readonly description: string;
    readonly sample: string;
  };
  readonly together: {
    readonly title: string;
    readonly description: string;
    readonly sample: string;
  };
}) {
  return newYearWebsiteOrder.flatMap((id) => {
    const newSite = newYearSites.find((site) => {
      return site.id === id;
    });
    if (newSite) {
      return [{ ...newSite, ...copy.newYearSites[newSite.id] }];
    }
    const reused = studioSites.find((site) => {
      return site.slug === id;
    });
    if (
      !reused ||
      (id !== "fireworks" && id !== "train" && id !== "together")
    ) {
      return [];
    }
    return [
      {
        ...reused,
        slug: `new-year-${reused.slug}`,
        ...copy[id],
        ...studioPreview(reused.slug),
        item: undefined,
      },
    ];
  });
}

type HolidayMode = "christmas" | "newYear" | "both";

export function useHolidayTemplates(): HolidayMode | undefined {
  const switches = useLastResolved(featureSwitches$);
  const christmas = switches?.[FeatureSwitchKey.HolidayTemplates] === true;
  if (switches?.[FeatureSwitchKey.NewYear] === true) {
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

function rideAsset(file: string) {
  return platformStaticAssetUrl(
    `views/okou-page/assets/holiday-night-ride-94242ee01708/${file}`,
  );
}

const RIDE_LAYER = "absolute inset-0 size-full max-w-none select-none";

/**
 * The goose pulls 2027 across the entry, its hat above the pill's top edge.
 * Each layer turns around its own joint; `holidayRideRef$` moves them by their
 * `data-ride` name.
 */
function HolidayRide() {
  return (
    <span
      aria-hidden
      className="pointer-events-none relative -mt-2 block aspect-[360/255] h-11 shrink-0 @2xl:-mt-3 @2xl:h-14"
    >
      <img
        alt=""
        data-ride="sled"
        className={cn(RIDE_LAYER, "origin-[58%_90%]")}
        src={rideAsset("sled.webp")}
      />
      <span data-ride="bob" className="absolute inset-0">
        <img
          alt=""
          data-ride="leg-back"
          className={cn(RIDE_LAYER, "origin-[37%_85%]")}
          src={rideAsset("leg-back.webp")}
        />
        <img
          alt=""
          data-ride="leg-front"
          className={cn(RIDE_LAYER, "origin-[24%_84%]")}
          src={rideAsset("leg-front.webp")}
        />
        <img
          alt=""
          data-ride="goose"
          className={cn(RIDE_LAYER, "origin-[30%_85%]")}
          src={rideAsset("goose.webp")}
        />
      </span>
      {/* An SVG inside Button is sized as an icon, so its wrapper moves. */}
      <span data-ride="sparkler" className="absolute left-[76%] top-[19%] flex">
        <Sparkler />
      </span>
    </span>
  );
}

function Sparkler() {
  return (
    <svg viewBox="-8 -8 16 16" fill="none" strokeLinecap="round">
      <path
        stroke="#fff0c4"
        strokeWidth="0.8"
        d="M1.8 0H7M.9 1.6 3.5 6.1M-.9 1.6-3.5 6.1M-1.8 0H-7M-.9-1.6-3.5-6.1M.9-1.6 3.5-6.1"
      />
      <path
        stroke="#ffd98a"
        strokeWidth="0.8"
        d="M1.6.9 3.8 2.2M0 1.8V4.4M-1.6.9-3.8 2.2M-1.6-.9-3.8-2.2M0-1.8V-4.4M1.6-.9 3.8-2.2"
      />
      <circle r="1.3" fill="#ffffff" />
    </svg>
  );
}

const PEEK_CARDS = [
  { id: "C29", className: "-rotate-6" },
  { id: "C41", className: "rotate-3 delay-75" },
  { id: "C26", className: "-rotate-3 delay-150" },
] as const;

/** What the studio holds: folded away at rest, shown while the pill is wide. */
function HolidayPeek() {
  const { t } = useTranslation();
  return (
    <span
      aria-hidden
      className="-ml-3 hidden max-w-0 self-stretch overflow-hidden duration-300 ease-out group-hover/holiday:max-w-80 group-focus-visible/holiday:max-w-80 motion-safe:transition-[max-width] @2xl:flex"
    >
      <span className="flex w-max items-center gap-2.5 pl-1.5">
        <span className="font-normal text-on-filled/80">
          {"· "}
          {t(($) => {
            return $.chat.holidayTemplates.summary;
          })}
        </span>
        <span className="flex -space-x-3 pr-1">
          {PEEK_CARDS.map(({ id, className }) => {
            return (
              <img
                key={id}
                alt=""
                className={cn(
                  "h-10 w-8 max-w-none translate-y-10 select-none rounded-sm shadow-surface duration-300 ease-out group-hover/holiday:translate-y-1.5 group-focus-visible/holiday:translate-y-1.5 motion-safe:transition-transform",
                  className,
                )}
                src={platformStaticAssetUrl(
                  `views/okou-page/assets/holiday-entry-peek-f83ab10b7ade/${id}.webp`,
                )}
              />
            );
          })}
        </span>
      </span>
    </span>
  );
}

const ENTRY_SHAPE =
  "h-10 gap-3 rounded-full px-2.5 @2xl:h-12 @2xl:pl-6 @2xl:pr-2";
const ENTRY_TITLE = "hidden font-semibold tracking-tight @2xl:inline";

/**
 * Beside the greeting, the narrow home has room for the goose alone. The wide
 * pill grows to the left over the greeting's line, so its resting size is held
 * by an invisible copy and nothing around it moves.
 */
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
  const rideRef = useSet(holidayRideRef$);
  return (
    <div className="relative z-10 shrink-0">
      <span
        aria-hidden
        className={cn("invisible flex items-center text-sm", ENTRY_SHAPE)}
      >
        <span className={ENTRY_TITLE}>{title}</span>
        <span className="aspect-[360/255] h-11 shrink-0 @2xl:h-14" />
        <span className="hidden size-8 shrink-0 @2xl:block" />
      </span>
      <Button
        ref={rideRef}
        type="button"
        variant="quiet"
        size="lg"
        aria-label={title}
        className={cn(
          "group/holiday absolute right-0 top-0 isolate touch-manipulation text-on-filled hover:bg-transparent hover:text-on-filled active:bg-transparent",
          ENTRY_SHAPE,
        )}
        onClick={() => {
          openHolidayTemplates();
        }}
      >
        {/* A long greeting fades out under the wide pill instead of being cut. */}
        <span
          aria-hidden
          className="pointer-events-none absolute -inset-y-3 -left-12 right-6 -z-20 bg-linear-to-r from-transparent to-background to-[48px] opacity-0 group-hover/holiday:opacity-100 group-focus-visible/holiday:opacity-100 @max-2xl:hidden"
        />
        <span
          aria-hidden
          className="absolute inset-0 -z-10 overflow-hidden rounded-full bg-[#0c2444] dark:ring-1 dark:ring-on-filled/15"
        >
          <span
            data-ride-ground
            className="flex h-full w-max [transform:translateX(-33.3333%)]"
          >
            {["left", "middle", "right"].map((part) => {
              return (
                <img
                  key={part}
                  alt=""
                  className="-mr-px h-full w-auto max-w-none select-none"
                  src={rideAsset("night.webp")}
                />
              );
            })}
          </span>
          <canvas className="absolute inset-0 size-full" />
        </span>
        <span className={ENTRY_TITLE}>{title}</span>
        <HolidayPeek />
        <HolidayRide />
        <span
          aria-hidden
          className="hidden size-8 shrink-0 items-center justify-center rounded-full bg-on-filled/15 transition-colors group-hover/holiday:bg-on-filled group-hover/holiday:text-[#0c2444] @2xl:flex"
        >
          <ArrowRight />
        </span>
      </Button>
    </div>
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
  const newYear = season === "newYear";
  const itemClass = cn(
    "px-2.5 text-xs @lg:px-3.5 @lg:text-sm",
    newYear
      ? "text-on-filled/85 not-data-checked:hover:bg-on-filled/15 not-data-checked:hover:text-on-filled data-checked:bg-on-filled data-checked:text-slate-900"
      : "text-emerald-950/75 not-data-checked:hover:bg-on-filled/40 not-data-checked:hover:text-emerald-950 data-checked:bg-on-filled data-checked:text-emerald-950",
  );
  return (
    <SegmentControl<typeof season>
      aria-label={copy.holidayTitle}
      value={season}
      onValueChange={changeSeason}
      className={cn(
        "h-8 p-0.5 backdrop-blur-sm @lg:h-9",
        newYear
          ? "bg-on-filled/16 ring-1 ring-inset ring-on-filled/20"
          : "bg-emerald-950/10 ring-1 ring-inset ring-emerald-950/8",
      )}
    >
      <SegmentControlItem value="christmas" className={itemClass}>
        {copy.christmas}
      </SegmentControlItem>
      <SegmentControlItem value="newYear" className={itemClass}>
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
  const searchTemplates = useSet(signals.taskChips.home.searchTemplates$);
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
      ? buildNewYearWebsites(copy)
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
          newYear
            ? "bg-slate-950 text-on-filled"
            : "bg-sky-100 text-emerald-950",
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
          onChange={searchTemplates}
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
