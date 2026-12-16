export interface WebsiteTemplateItem {
  readonly id: `website-template:${string}`;
  readonly slug: string;
  readonly title: string;
  readonly description: string;
  readonly templateId: `template:${string}`;
  readonly previewUrl: string;
  readonly previewVideoUrl?: string;
  readonly previewImageUrl: string;
  /**
   * `skill` packages own their build, checks and staging in `SKILL.md` (the
   * industry website templates). Omitted for the original Website Studio
   * packages, which share the compose/verify/stage workflow.
   */
  readonly packageWorkflow?: "skill";
}

// Curated user-facing website picker catalog backed by private R2
// packages.
const WEBSITE_TEMPLATE_PREVIEW_BASE_URL =
  "https://static.vm0.io/vm0/artifact-templates/website/website-studio-v2-20260727-ccff774";

export const WEBSITE_TEMPLATE_ITEMS: readonly WebsiteTemplateItem[] = [
  {
    id: "website-template:black-slabs",
    slug: "black-slabs",
    title: "Black Slabs",
    description:
      "High-contrast editorial website template with monolithic typography, full-bleed showcase panels, metric cards, and electric-indigo accents.",
    templateId: "template:black-slabs",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/black-slabs-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/black-slabs-preview-960x540.webp`,
  },
  {
    id: "website-template:blueprint-grid",
    slug: "blueprint-grid",
    title: "Blueprint Grid",
    description:
      "Blueprint-inspired website template with oversized uppercase type, mono labels, ruled editorial grids, and cobalt navigation details.",
    templateId: "template:blueprint-grid",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/blueprint-grid-example.html`,
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/blueprint-grid-8a1f3ec2f797.mp4",
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/blueprint-grid-preview-960x540.webp`,
  },
  {
    id: "website-template:coastal-hotel",
    slug: "coastal-hotel",
    title: "Coastal Hotel",
    description:
      "Hospitality website template with a crest-style hero, postcard cards, coastal contour details, hairline lists, and travel editorial motion.",
    templateId: "template:coastal-hotel",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/coastal-hotel-example.html`,
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/coastal-hotel-2678bd478d12.mp4",
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/coastal-hotel-preview-960x540.webp`,
  },
  {
    id: "website-template:events-cobalt",
    slug: "events-cobalt",
    title: "Cobalt",
    description:
      "Registration-first website template for conferences and workshops with a rotating cobalt 3D sculpture, interactive speaker cards, a session planner and tiered passes.",
    templateId: "template:events-cobalt",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-cobalt-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/events-cobalt-176c6a9146f2.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-cobalt-9774f6339b/events-cobalt-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:dot-matrix",
    slug: "dot-matrix",
    title: "Dot Matrix",
    description:
      "Kinetic website template with LED dot-matrix imagery, an oversized organic wordmark, numbered service indexing, and scrolling tag marquees.",
    templateId: "template:dot-matrix",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/dot-matrix-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/dot-matrix-preview-960x540.webp`,
  },
  {
    id: "website-template:frame-stack",
    slug: "frame-stack",
    title: "Frame Stack",
    description:
      "Architectural website template with full-bleed connected frames, coordinate labels, axon-style hero blocks, and stacked scroll sections.",
    templateId: "template:frame-stack",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/frame-stack-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/frame-stack-preview-960x540.webp`,
  },
  {
    id: "website-template:frosted-scatter",
    slug: "frosted-scatter",
    title: "Frosted Scatter",
    description:
      "Frosted-glass website template with scattered parallax photography, a flashlight grid cursor, line-by-line copy, and oversized numeric storytelling.",
    templateId: "template:frosted-scatter",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/frosted-scatter-example.html`,
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/frosted-scatter-1c83652f944f.mp4",
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/frosted-scatter-preview-960x540.webp`,
  },
  {
    id: "website-template:gallery-wall",
    slug: "gallery-wall",
    title: "Gallery Wall",
    description:
      "Art-forward website template with cream canvas, painterly texture, framed artwork modules, accession labels, and serif editorial rhythm.",
    templateId: "template:gallery-wall",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/gallery-wall-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/gallery-wall-preview-960x540.webp`,
  },
  {
    id: "website-template:glass-bloom",
    slug: "glass-bloom",
    title: "Glass Bloom",
    description:
      "Soft glassmorphism website template with frosted panels, blooming gradient light, italic serif accents, and pinned device storytelling.",
    templateId: "template:glass-bloom",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/glass-bloom-example.html`,
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/glass-bloom-cfd14abb0e90.mp4",
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/glass-bloom-preview-960x540.webp`,
  },
  {
    id: "website-template:serif-stack",
    slug: "serif-stack",
    title: "Serif Stack",
    description:
      "Minimal serif website template with stacked cover sections, playful gravity tag clouds, scattered photos, and a characterful footer.",
    templateId: "template:serif-stack",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/serif-stack-example.html`,
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/serif-stack-d48a0312b6c0.mp4",
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/serif-stack-preview-960x540.webp`,
  },
  {
    id: "website-template:sticker-pop",
    slug: "sticker-pop",
    title: "Sticker Pop",
    description:
      "Playful website template with sticker cards, outlined serif type, warm cream palette, circular imagery, and sticky story panels.",
    templateId: "template:sticker-pop",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/sticker-pop-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/sticker-pop-preview-960x540.webp`,
  },
  {
    id: "website-template:warm-cards",
    slug: "warm-cards",
    title: "Warm Cards",
    description:
      "Playful website template with a numbered color-block sidebar, soft full-screen cards, image-led hero, ticker content, and oversized footer wordmark.",
    templateId: "template:warm-cards",
    previewUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/warm-cards-example.html`,
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/warm-cards-preview-960x540.webp`,
  },
  {
    id: "website-template:culture-stickerbomb",
    slug: "culture-stickerbomb",
    title: "Stickerbomb",
    description:
      "Ticket-first website template for museums, galleries and cultural venues with tilted sticker slabs, ink-stroked cards, hard offset shadows and a booking stub in the hero.",
    templateId: "template:culture-stickerbomb",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-stickerbomb-b9efd2ace5/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/culture-stickerbomb-ddf9c6127df7.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-stickerbomb-b9efd2ace5/culture-stickerbomb-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:hotel-daylight",
    slug: "hotel-daylight",
    title: "Daylight",
    description:
      "Editorial website template for boutique hotels, design apartments and B&Bs with full-bleed photography, oversized italic type, host-led stories and direct booking.",
    templateId: "template:hotel-daylight",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-daylight-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/hotel-daylight-5a810ca7102e.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-daylight-9774f6339b/hotel-daylight-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:hotel-cumulus",
    slug: "hotel-cumulus",
    title: "Cumulus",
    description:
      "Direct-booking website template for holiday homes and B&Bs with moss-green accents, soft cloud shapes, generous photography and a date picker in the hero.",
    templateId: "template:hotel-cumulus",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-cumulus-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/hotel-cumulus-4b5b2a72156a.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-cumulus-9774f6339b/hotel-cumulus-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:restaurant-roundel",
    slug: "restaurant-roundel",
    title: "Roundel",
    description:
      "Booking-first website template for neighborhood restaurants and cafés with mustard color blocks, bold condensed type, circular food photography and a rotating weekday-specials wheel.",
    templateId: "template:restaurant-roundel",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-roundel-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/restaurant-roundel-a512e8b8bd01.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-roundel-9774f6339b/restaurant-roundel-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:beauty-riot",
    slug: "beauty-riot",
    title: "Riot",
    description:
      "Editorial storefront template for independent fashion and accessories brands with oversized condensed type, bold campaign photography, cherry-pink accents and interactive product galleries.",
    templateId: "template:beauty-riot",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-riot-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/beauty-riot-72dc968295db.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-riot-9774f6339b/beauty-riot-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:health-monochrome",
    slug: "health-monochrome",
    title: "Monochrome",
    description:
      "Brand-led website template for dental studios, clinics and wellness practices with black-and-white portraits, oversized serif headlines, scroll-driven galleries and a visit-request flow.",
    templateId: "template:health-monochrome",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-monochrome-9f8a75e934/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/health-monochrome-6abb8f23c1e0.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-monochrome-9f8a75e934/health-monochrome-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:professional-halftone",
    slug: "professional-halftone",
    title: "Halftone",
    description:
      "Editorial website template for consultancies and professional firms with halftone photography, kinetic serif headlines, interactive charts and a scroll-driven descent through the clouds.",
    templateId: "template:professional-halftone",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-halftone-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/professional-halftone-b39ed2c0ea62.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-halftone-9774f6339b/professional-halftone-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:realestate-axon",
    slug: "realestate-axon",
    title: "Axon",
    description:
      "Website template for residential developments with cinematic night imagery, oversized typography, scrolling scenes and an interactive 3D floor-by-floor home selector.",
    templateId: "template:realestate-axon",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-axon-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/realestate-axon-29ec7f93cd31.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-axon-9774f6339b/realestate-axon-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creative-orbit",
    slug: "creative-orbit",
    title: "Orbit",
    description:
      "Portfolio website template for creative studios and photographers with a rotating 3D globe of projects, cinematic case transitions, neon accents and a persistent inquiry button.",
    templateId: "template:creative-orbit",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-orbit-20261214-8dfc02cc/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creative-orbit-3f2fcffa9169.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-orbit-20261214-8dfc02cc/creative-orbit-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creator-signature",
    slug: "creator-signature",
    title: "Signature",
    description:
      "Editorial website template for coaches, course creators and independent educators with oversized italic typography, intimate portraits, cinematic scrolling and a booking flow.",
    templateId: "template:creator-signature",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-signature-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creator-signature-680e693efa8d.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-signature-9774f6339b/creator-signature-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:consumer-ember",
    slug: "consumer-ember",
    title: "Ember",
    description:
      "Shop template for beverage and packaged-food brands with cinematic coastal photography, vivid orange accents, rotating product packaging and built-in subscription options.",
    templateId: "template:consumer-ember",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-ember-9774f6339b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/consumer-ember-04744fd10b2a.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-ember-9774f6339b/consumer-ember-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:saas-glassline",
    slug: "saas-glassline",
    title: "Glassline",
    description:
      "Product website template for AI apps and SaaS startups with a rotating 3D phone, a waveform that curls into a ring, five short product demos and a trial or demo booking.",
    templateId: "template:saas-glassline",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-glassline-081199064a/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/saas-glassline-a935cee46fe3.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-glassline-081199064a/saas-glassline-preview-960x540.webp",
    packageWorkflow: "skill",
  },
];

export function findWebsiteTemplateItem(
  id: string,
): WebsiteTemplateItem | undefined {
  return WEBSITE_TEMPLATE_ITEMS.find((item) => {
    return item.id === id || item.slug === id || item.templateId === id;
  });
}
