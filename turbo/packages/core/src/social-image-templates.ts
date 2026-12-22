// Stable selection IDs travel through the existing illustration template field.
// New selections use one reference per design. Previously saved messages can
// also name a specific placement and its original layout.
export const SOCIAL_IMAGE_BASE =
  "https://static.vm0.io/vm0/artifact-templates/illustration/social-v1";

export const LEGACY_SOCIAL_DESIGNS = [
  { slug: "in-motion", title: "In Motion" },
  { slug: "solar-veil", title: "Solar Veil" },
  { slug: "offstage", title: "Offstage" },
  { slug: "panino", title: "Panino" },
  { slug: "casa-lido", title: "Casa Lido" },
  { slug: "form-forum", title: "Form Forum" },
  { slug: "a-year-of-growth", title: "A Year of Growth" },
  { slug: "fashion-after-ai", title: "Fashion After AI" },
  { slug: "the-art-of-looking", title: "The Art of Looking" },
  { slug: "winter-edit", title: "Winter Edit" },
  { slug: "atelier-folio", title: "Atelier × Folio" },
  { slug: "alma-rios", title: "Alma Rios" },
  { slug: "how-teams-take-shape", title: "How Teams Take Shape" },
  { slug: "summer-release", title: "Summer Release" },
  { slug: "one-afternoon", title: "One Afternoon" },
  { slug: "join-our-studio", title: "Join Our Studio" },
] as const;

// Add new designs here with a single feed.webp cover. Only the original
// catalog has separate reference assets for previously saved placements.
export const SOCIAL_DESIGNS = [...LEGACY_SOCIAL_DESIGNS] as const;

function preset<P extends string, K extends string>(
  platform: P,
  placement: K,
  width: number,
  height: number,
  layout: string,
) {
  return { platform, placement, width, height, layout } as const;
}

export const SOCIAL_FORMATS = [
  preset("Instagram", "portraitPost", 1080, 1350, "feed"),
  preset("Instagram", "squarePost", 1080, 1080, "square"),
  preset("Instagram", "storyReel", 1080, 1920, "story"),
  preset("Instagram", "landscapePost", 1080, 566, "land"),
  preset("Instagram", "portraitPhoto", 1080, 1440, "post"),
  preset("Facebook", "landscapePost", 1080, 566, "land"),
  preset("Facebook", "squarePost", 1080, 1080, "square"),
  preset("Facebook", "story", 1080, 1920, "story"),
  preset("Facebook", "portraitAd", 1440, 1800, "feed"),
  preset("Facebook", "squareAd", 1440, 1440, "square"),
  preset("Facebook", "cover", 851, 315, "cover"),
  preset("Facebook", "eventCover", 1920, 1005, "land"),
  preset("LinkedIn", "squarePost", 1200, 1200, "square"),
  preset("LinkedIn", "linkPreview", 1200, 627, "land"),
  preset("LinkedIn", "singleAd", 1200, 628, "land"),
  preset("LinkedIn", "portraitAd", 720, 900, "feed"),
  preset("LinkedIn", "tallAd", 600, 900, "pin"),
  preset("LinkedIn", "profileCover", 1584, 396, "profile"),
  preset("LinkedIn", "articleCover", 1920, 1080, "wide"),
  preset("X", "landscapePost", 1200, 675, "wide"),
  preset("X", "landscapePhoto", 1280, 720, "wide"),
  preset("X", "squarePost", 1080, 1080, "square"),
  preset("X", "portraitPhoto", 720, 1280, "story"),
  preset("X", "singleAd", 1200, 628, "land"),
  preset("X", "header", 1500, 500, "header"),
  preset("TikTok", "portraitCarousel", 1080, 1920, "story"),
  preset("TikTok", "landscapeCarousel", 1200, 628, "land"),
  preset("TikTok", "squareCarousel", 640, 640, "square"),
  preset("Pinterest", "pin", 1000, 1500, "pin"),
  preset("Pinterest", "squarePin", 1000, 1000, "square"),
  preset("Pinterest", "cover", 800, 450, "wide"),
  preset("YouTube", "thumbnail", 1280, 720, "video"),
  preset("YouTube", "hdThumbnail", 3840, 2160, "video"),
  preset("YouTube", "podcastCover", 1280, 1280, "square"),
  preset("Threads", "portraitPhoto", 1440, 1920, "post"),
  preset("Threads", "squarePost", 1080, 1080, "square"),
  preset("Threads", "portraitPost", 1080, 1350, "feed"),
] as const;

export type SocialFormat = (typeof SOCIAL_FORMATS)[number];
type SocialDesign = (typeof SOCIAL_DESIGNS)[number];

export function socialImageSelection(
  design: SocialDesign,
  format?: SocialFormat,
) {
  return {
    design,
    format,
    id: format
      ? `social-image:${design.slug}:${format.platform}:${format.placement}`
      : `social-image:${design.slug}`,
    url: `${SOCIAL_IMAGE_BASE}/${design.slug}/${format?.layout ?? "feed"}.webp`,
  };
}

export function findSocialImage(id: string) {
  if (!id.startsWith("social-image:")) {
    return undefined;
  }
  const [, slug, platform, placement, extra] = id.split(":");
  const designs =
    platform === undefined ? SOCIAL_DESIGNS : LEGACY_SOCIAL_DESIGNS;
  const design = designs.find((item) => {
    return item.slug === slug;
  });
  if (design && platform === undefined) {
    return socialImageSelection(design);
  }
  const format = SOCIAL_FORMATS.find((item) => {
    return item.platform === platform && item.placement === placement;
  });
  return design && format && extra === undefined
    ? socialImageSelection(design, format)
    : undefined;
}
