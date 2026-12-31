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
// packages. Array order is picker order: newest templates come first.
const WEBSITE_TEMPLATE_PREVIEW_BASE_URL =
  "https://static.vm0.io/vm0/artifact-templates/website/website-studio-v2-20260727-ccff774";

export const WEBSITE_TEMPLATE_ITEMS: readonly WebsiteTemplateItem[] = [
  {
    id: "website-template:beauty-pleat",
    slug: "beauty-pleat",
    title: "Pleat",
    description:
      "A curl studio with a haircut finder, illustrated care notes and a guided appointment form.",
    templateId: "template:beauty-pleat",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-pleat-3071e71ff5/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/beauty-pleat-8600640532ae.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-pleat-3071e71ff5/beauty-pleat-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:consumer-penumbra",
    slug: "consumer-penumbra",
    title: "Penumbra",
    description:
      "A ceramic wall light with an adjustable shade, an exploded view and a choice of finishes.",
    templateId: "template:consumer-penumbra",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-penumbra-b5baf77dba/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/consumer-penumbra-e8acd43247f6.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-penumbra-b5baf77dba/consumer-penumbra-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creator-overprint",
    slug: "creator-overprint",
    title: "Overprint",
    description:
      "A two-colour printmaking course with a hands-on registration exercise, lessons and live critiques.",
    templateId: "template:creator-overprint",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-overprint-ffea19c965/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creator-overprint-4a1222616a70.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-overprint-ffea19c965/creator-overprint-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:health-cadence",
    slug: "health-cadence",
    title: "Cadence",
    description:
      "A recovery studio with a changing portrait gallery, timed cooldown sessions and two locations.",
    templateId: "template:health-cadence",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-cadence-9ffc40799d/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/health-cadence-6bd702d63ee5.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-cadence-9ffc40799d/health-cadence-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:hotel-nocturne",
    slug: "hotel-nocturne",
    title: "Nocturne",
    description:
      "A guided night walk through the rainforest with a trail to follow, wildlife sounds and tour dates.",
    templateId: "template:hotel-nocturne",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-nocturne-cd04427b9e/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/hotel-nocturne-d8262d8651c9.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/hotel-nocturne-cd04427b9e/hotel-nocturne-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:realestate-loomlight",
    slug: "realestate-loomlight",
    title: "Loomlight",
    description:
      "A riverside mill conversion with material studies, apartment layouts and private viewings.",
    templateId: "template:realestate-loomlight",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-loomlight-0bdcab1ce4/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/realestate-loomlight-3baa8c6ca3cc.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-loomlight-0bdcab1ce4/realestate-loomlight-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:realestate-sunprint",
    slug: "realestate-sunprint",
    title: "Sunprint",
    description:
      "A studio rental guide with sunlit workshop tours, day rates and a way to arrange a visit.",
    templateId: "template:realestate-sunprint",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-sunprint-171e6711ae/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/realestate-sunprint-3e6456d57fda.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/realestate-sunprint-171e6711ae/realestate-sunprint-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:restaurant-tideglass",
    slug: "restaurant-tideglass",
    title: "Tideglass",
    description:
      "A coastal restaurant with a journey from catch to plate, individual menu pages and table reservations.",
    templateId: "template:restaurant-tideglass",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-tideglass-ff0b26280b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/restaurant-tideglass-2326ec48310e.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-tideglass-ff0b26280b/restaurant-tideglass-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:saas-beamline",
    slug: "saas-beamline",
    title: "Beamline",
    description:
      "A stage lighting tool with a folding curtain, an interactive rehearsal and timed lighting cues.",
    templateId: "template:saas-beamline",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-beamline-47b6a6085b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/saas-beamline-f3eaea1aa0e6.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-beamline-47b6a6085b/saas-beamline-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:saas-sounding",
    slug: "saas-sounding",
    title: "Sounding",
    description:
      "An acoustic survey system that dives below the surface to show how seafloor maps are made.",
    templateId: "template:saas-sounding",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-sounding-88755e313b/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/saas-sounding-f5fbc3424f89.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-sounding-88755e313b/saas-sounding-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:beauty-mistgallery",
    slug: "beauty-mistgallery",
    title: "Mist Gallery",
    description:
      "An immersive beauty collection with a liquid brush trail, a rotating room index and a 3D gallery of product stories.",
    templateId: "template:beauty-mistgallery",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-mistgallery-7dc6065561/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/beauty-mistgallery-fef100c12a74.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/beauty-mistgallery-7dc6065561/beauty-mistgallery-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:consumer-limelight",
    slug: "consumer-limelight",
    title: "Limelight",
    description:
      "A drink launch with a draggable 3D lineup, individual flavour palettes and a scroll through the ingredients.",
    templateId: "template:consumer-limelight",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-limelight-e48bfcceb7/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/consumer-limelight-b6c8674f7a2c.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/consumer-limelight-e48bfcceb7/consumer-limelight-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creative-driftwall",
    slug: "creative-driftwall",
    title: "Driftwall",
    description:
      "A photography agency portfolio with a drifting image wall, an artist directory and commissioned work.",
    templateId: "template:creative-driftwall",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-driftwall-9665872b93/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creative-driftwall-7545ccd986f5.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-driftwall-9665872b93/creative-driftwall-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creative-tearline",
    slug: "creative-tearline",
    title: "Tearline",
    description:
      "A design studio site with a cut-paper opening, an expanding portfolio mosaic and an interactive pricing desk.",
    templateId: "template:creative-tearline",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-tearline-3823adc793/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creative-tearline-d1d8b6ddc0f1.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creative-tearline-3823adc793/creative-tearline-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:creator-posterfield",
    slug: "creator-posterfield",
    title: "Posterfield",
    description:
      "A podcast home with floating badges, draggable episode posters, guest profiles and an audio player.",
    templateId: "template:creator-posterfield",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-posterfield-6b509f1236/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creator-posterfield-254f3d259366.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/creator-posterfield-6b509f1236/creator-posterfield-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:culture-stillwater",
    slug: "culture-stillwater",
    title: "Stillwater",
    description:
      "A virtual exhibition with a walk through a reflective 3D gallery, artwork notes and a collection index.",
    templateId: "template:culture-stillwater",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-stillwater-d40e7306fe/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/culture-stillwater-13181ef37731.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-stillwater-d40e7306fe/culture-stillwater-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:culture-understory",
    slug: "culture-understory",
    title: "Understory",
    description:
      "A nonprofit impact report with layered photography, chapter navigation and animated data stories.",
    templateId: "template:culture-understory",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-understory-a55fa5a3ec/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/culture-understory-6629767e5fe7.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-understory-a55fa5a3ec/culture-understory-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:events-bigtop",
    slug: "events-bigtop",
    title: "Bigtop",
    description:
      "A music festival guide with an interactive stage, a performing artist wall, schedules and ticket options.",
    templateId: "template:events-bigtop",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-bigtop-764ea4a201/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/events-bigtop-99e43f40efd7.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-bigtop-764ea4a201/events-bigtop-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:events-frieze",
    slug: "events-frieze",
    title: "Frieze",
    description:
      "A team retreat invitation with tactile felt lettering, city scenes, daily plans and travel details.",
    templateId: "template:events-frieze",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-frieze-18f58434ff/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/events-frieze-24b020670554.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/events-frieze-18f58434ff/events-frieze-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:health-nimbus",
    slug: "health-nimbus",
    title: "Nimbus",
    description:
      "A dental clinic site with a day-to-night 3D flight, treatment chapters and a consultation request.",
    templateId: "template:health-nimbus",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-nimbus-55aa9bdacf/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/health-nimbus-dc0b54f40a34.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/health-nimbus-55aa9bdacf/health-nimbus-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:professional-casefile",
    slug: "professional-casefile",
    title: "Casefile",
    description:
      "A law firm site with two-tone aerial imagery, a rising case folder, practice areas and legal insights.",
    templateId: "template:professional-casefile",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-casefile-2047582456/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/professional-casefile-25200dae73cf.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-casefile-2047582456/professional-casefile-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:professional-tessera",
    slug: "professional-tessera",
    title: "Tessera",
    description:
      "An operations consulting site with an animated office story, diagnostic questions and a two-step inquiry.",
    templateId: "template:professional-tessera",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-tessera-b45d0f9119/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/professional-tessera-da7ddeff573b.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/professional-tessera-b45d0f9119/professional-tessera-preview-960x540.webp",
    packageWorkflow: "skill",
  },
  {
    id: "website-template:restaurant-stacker",
    slug: "restaurant-stacker",
    title: "Stacker",
    description:
      "A bagel bar with a 3D sandwich that assembles on scroll, a photo gallery, opening hours and pickup details.",
    templateId: "template:restaurant-stacker",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-stacker-7dd52d1f2a/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/restaurant-stacker-e60f1afa96b4.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/restaurant-stacker-7dd52d1f2a/restaurant-stacker-preview-960x540.webp",
    packageWorkflow: "skill",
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
    id: "website-template:culture-stickerbomb",
    slug: "culture-stickerbomb",
    title: "Stickerbomb",
    description:
      "Ticket-first website template for museums, galleries and cultural venues with tilted sticker slabs, ink-stroked cards, hard offset shadows and a booking stub in the hero.",
    templateId: "template:culture-stickerbomb",
    previewUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/culture-stickerbomb-b9efd2ace5/index.html",
    previewVideoUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/motion/culture-stickerbomb-d5288ac8eda4.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/hotel-daylight-668244eb182e.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/hotel-cumulus-2f9bd0a02415.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/restaurant-roundel-63e97b11a485.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/health-monochrome-8256e6c79723.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/professional-halftone-b7860d24f57c.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creative-orbit-a1771c8e16d3.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/creator-signature-b19d608a9508.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/consumer-ember-8fe84dcaccd9.mp4",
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
      "https://static.vm0.io/vm0/artifact-templates/website/motion/saas-glassline-4a3b69d81523.mp4",
    previewImageUrl:
      "https://static.vm0.io/vm0/artifact-templates/website/saas-glassline-081199064a/saas-glassline-preview-960x540.webp",
    packageWorkflow: "skill",
  },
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
    previewImageUrl: `${WEBSITE_TEMPLATE_PREVIEW_BASE_URL}/coastal-hotel-preview-960x540.webp`,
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
];

export function findWebsiteTemplateItem(
  id: string,
): WebsiteTemplateItem | undefined {
  return WEBSITE_TEMPLATE_ITEMS.find((item) => {
    return item.id === id || item.slug === id || item.templateId === id;
  });
}
