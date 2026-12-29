import { ENGLISH_TEMPLATE_SEARCH } from "../../i18n/resources.ts";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { holidayAsset } from "./holiday-cards.tsx";
import { newYearSites, newYearWebsiteOrder } from "./new-year-templates.ts";

const english = ENGLISH_TEMPLATE_SEARCH.holidays;
const gesturePermissions = "camera 'src'; fullscreen 'src'";

const studioSites = [
  { slug: "tree", iframeAllow: gesturePermissions },
  { slug: "train" },
  { slug: "fireworks", iframeAllow: gesturePermissions },
  { slug: "booth", iframeAllow: "camera 'src'" },
  { slug: "tinsel" },
  { slug: "together", iframeAllow: "clipboard-write 'src'" },
] as const;

type StudioSiteSlug = (typeof studioSites)[number]["slug"];
type NewYearSiteId = (typeof newYearSites)[number]["id"];
type SharedNewYearSlug = "fireworks" | "train" | "together";

export type HolidaySeason = "christmas" | "newYear";

export interface HolidaySiteCopy {
  readonly title: string;
  readonly description: string;
  readonly sample: string;
}

export interface HolidayWebsiteCopy {
  readonly christmas: string;
  readonly newYear: string;
  readonly newYearSites: Record<NewYearSiteId, HolidaySiteCopy>;
  readonly tree: HolidaySiteCopy;
  readonly train: HolidaySiteCopy;
  readonly fireworks: HolidaySiteCopy;
  readonly booth: HolidaySiteCopy;
  readonly tinsel: HolidaySiteCopy;
  readonly together: HolidaySiteCopy;
}

export interface HolidayWebsiteEntry {
  readonly englishTitle: string;
  readonly slug: string;
  readonly title: string;
  readonly description: string;
  readonly sample: string;
  readonly previewUrl: string;
  readonly previewImageUrl: string;
  readonly previewVideoUrl: string;
  readonly iframeAllow?: string;
  readonly seasons: readonly HolidaySeason[];
}

// Each WebP is the first decoded frame of the same clip. Playground calls
// Snow Together "snow" and features a different game in place of Tinsel Mirrors.
function studioPreview(slug: StudioSiteSlug) {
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

function isSharedNewYearSlug(slug: string): slug is SharedNewYearSlug {
  return slug === "fireworks" || slug === "train" || slug === "together";
}

export function buildChristmasWebsites(copy: HolidayWebsiteCopy) {
  return studioSites.map((site) => {
    return {
      ...site,
      ...copy[site.slug],
      englishTitle: english[site.slug].title,
      ...studioPreview(site.slug),
      item: undefined,
    };
  });
}

export function buildNewYearWebsites(copy: HolidayWebsiteCopy) {
  return newYearWebsiteOrder.flatMap((id) => {
    const newSite = newYearSites.find((site) => {
      return site.id === id;
    });
    if (newSite) {
      return [
        {
          ...newSite,
          ...copy.newYearSites[newSite.id],
          englishTitle: english.newYearSites[newSite.id].title,
        },
      ];
    }
    const reused = studioSites.find((site) => {
      return site.slug === id;
    });
    if (!reused || !isSharedNewYearSlug(id)) {
      return [];
    }
    return [
      {
        ...reused,
        slug: `new-year-${reused.slug}`,
        ...copy[id],
        englishTitle: english[id].title,
        ...studioPreview(reused.slug),
        item: undefined,
      },
    ];
  });
}

/**
 * Every interactive website from New Year and Christmas Studios, deduplicated
 * while keeping New Year's curated order first and trailing Christmas-only
 * sites after.
 */
export function buildAllHolidayWebsites(
  copy: HolidayWebsiteCopy,
): readonly HolidayWebsiteEntry[] {
  const newYearEntries = newYearWebsiteOrder.flatMap<HolidayWebsiteEntry>(
    (id) => {
      const newSite = newYearSites.find((site) => {
        return site.id === id;
      });
      if (newSite) {
        return [
          {
            slug: newSite.slug,
            ...copy.newYearSites[newSite.id],
            englishTitle: english.newYearSites[newSite.id].title,
            previewUrl: newSite.previewUrl,
            previewImageUrl: newSite.previewImageUrl,
            previewVideoUrl: newSite.previewVideoUrl,
            ...("iframeAllow" in newSite
              ? { iframeAllow: newSite.iframeAllow }
              : {}),
            seasons: ["newYear"],
          },
        ];
      }
      const reused = studioSites.find((site) => {
        return site.slug === id;
      });
      if (!reused || !isSharedNewYearSlug(id)) {
        return [];
      }
      return [
        {
          ...reused,
          ...copy[id],
          englishTitle: english[id].title,
          ...studioPreview(reused.slug),
          seasons: ["newYear", "christmas"],
        },
      ];
    },
  );
  const christmasOnlyEntries = studioSites.flatMap<HolidayWebsiteEntry>(
    (site) => {
      if (isSharedNewYearSlug(site.slug)) {
        return [];
      }
      return [
        {
          ...site,
          ...copy[site.slug],
          englishTitle: english[site.slug].title,
          ...studioPreview(site.slug),
          seasons: ["christmas"],
        },
      ];
    },
  );
  return [...newYearEntries, ...christmasOnlyEntries];
}
