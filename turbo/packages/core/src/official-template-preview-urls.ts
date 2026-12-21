// Compact preview URL registries shared between the full template catalogs and
// official-template-preview so client URL checks do not bundle full catalogs.

export const PRESENTATION_EMBED_ASSET_BASE =
  "https://static.vm0.io/vm0/artifact-templates/presentation";

export const PRESENTATION_TEMPLATE_EMBED_PATHS = {
  chalkboard: "93d89127-26c6-5705-858d-6078de49cbbb/chalkboard.html",
  "cmf-fluted-glass": "cmf-v1/cmf-fluted-glass.html",
  "cmf-cnc-chamfer": "cmf-v1/cmf-cnc-chamfer.html",
  "cmf-celadon-glaze": "cmf-v1/cmf-celadon-glaze.html",
  "cmf-liquid-metal": "cmf-v1/cmf-liquid-metal.html",
  "cmf-anodized-aluminium": "cmf-v1/cmf-anodized-aluminium.html",
  "cmf-smoked-titanium": "cmf-v1/cmf-smoked-titanium.html",
  "cmf-brushed-steel": "cmf-v1/cmf-brushed-steel.html",
  "precision-minimal":
    "17b20f98-b406-48f6-a1b2-d1b8aa8cddbd/precision-minimal.html",
  "bold-signal": "20060873-61ca-47f0-9758-c282c6f56d2c/bold-signal.html",
  "editorial-luxury":
    "092790d3-0d22-47c3-b2c2-667f4a9cfd8d/editorial-luxury.html",
  "ambient-tide": "in-motion-v1/ambient-tide.html",
  "ambient-soundings": "in-motion-v1/ambient-soundings.html",
  "ambient-air": "in-motion-v1/ambient-air.html",
  "ambient-voile": "in-motion-v1/ambient-voile.html",
  "ambient-canopy": "in-motion-v1/ambient-canopy.html",
  "ambient-borealis": "in-motion-v1/ambient-borealis.html",
  "ambient-prism": "in-motion-v1/ambient-prism.html",
  "ambient-groove": "in-motion-v1/ambient-groove.html",
  "data-report-presentation":
    "920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html",
  mediterranean: "e2742073-5dc9-42b4-b8d9-7f740f6bbc22/mediterranean.html",
  "editorial-magazine-deck":
    "85360bd6-8b80-43ba-9c9c-001b7d96f205/editorial-magazine-deck.html",
  vantage: "acada4b0-952c-4354-a382-56dcf49bb7e9/vantage.html",
  "taped-consulting":
    "ffa53ff0-36b0-4bd1-b44a-4c2d8d66aaa6/taped-consulting.html",
  strata: "040ddb5c-6819-436a-bd3a-87cb5de2be0e/strata.html",
  "sticker-scrapbook":
    "f15ccce7-90f1-4773-b4c8-c7eaf903ce76/sticker-scrapbook.html",
  schoolhouse: "cb03f77b-982d-4708-8781-2a0ab450a4fb/schoolhouse.html",
  prospectus: "64a9b8c5-f89d-4379-998c-9da755f7ca62/prospectus.html",
  "pixel-glitch": "274e4cc3-d811-40a1-a091-526db9a62734/pixel-glitch.html",
  nocturne: "dd4ecb89-b6b1-4ed0-bfca-4ebf3db3a664/nocturne.html",
  "neo-brutalism": "4d8a4052-b43d-498a-81cc-b4c743103ff2/neo-brutalism.html",
  meridian: "58cc240d-7d84-49a7-92ba-57eea4168730/meridian.html",
  "blueprint-academy":
    "f64cd670-7565-483f-b872-117a18c0c414/blueprint-academy.html",
  "bloom-pitch": "d29707fb-9b85-44bc-be55-cf3cf082f68d/bloom-pitch.html",
  "playful-pop-deck":
    "6b2f388a-119f-4ecc-8638-5cc309779b67/playful-pop-deck.html",
  "mosaic-geometric-pitch":
    "65f0f224-4bf0-4b11-9f3e-ddb1a11b1ec3/mosaic-geometric-pitch.html",
  "lumina-creative-studio":
    "08fe05a2-a7dd-4355-822d-14fb6a0987b3/lumina-creative-studio.html",
  "landing-consulting-deck":
    "998aed16-60a1-4d84-b60e-1ab093de8fa6/landing-consulting-deck.html",
  "creative-agency-presentation":
    "527ad859-e0dd-4cfd-90a4-09e5030b71e1/creative-agency-presentation.html",
  "crayon-learning-deck":
    "63af1d38-51e8-493e-b975-1728f4f796da/crayon-learning-deck.html",
  "business-data-presentation":
    "95648bba-2a52-497e-b1b8-9cdd0cab9d93/business-data-presentation.html",
  "botane-organic-deck":
    "0babab92-7ad9-414e-b44f-7a060ed48bcc/botane-organic-deck.html",
  "playful-launch-presentation":
    "daf7c2d1-5195-4c09-ad4b-8d85778fc104/playful-launch-presentation.html",
} as const satisfies Readonly<Record<string, string>>;

export type PresentationTemplateEmbedSlug =
  keyof typeof PRESENTATION_TEMPLATE_EMBED_PATHS;

export function presentationTemplateEmbedUrl(
  slug: PresentationTemplateEmbedSlug,
): string {
  return `${PRESENTATION_EMBED_ASSET_BASE}/${PRESENTATION_TEMPLATE_EMBED_PATHS[slug]}`;
}

// Chats sent before the In Motion refresh still carry these exact URLs.
export const historicalPresentationCovers: ReadonlyMap<string, string> =
  new Map([
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/d50ccbf7-4245-5213-81a2-9bdd708ba85d/ambient-tide.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/cd3eacb0-807b-5d98-a1b4-2f249117cd4f/ambient-tide.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/5986215d-62cb-5c7e-8acf-86514a7aec8c/ambient-soundings.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/ba4bea15-4817-5be0-9317-4dd054e0c503/ambient-soundings.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/42e8277a-fcf0-580a-9d67-50f29177c0ac/ambient-air.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/18e069a8-3d02-56fd-a164-4f279cd2e33e/ambient-air.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/00f03506-0e34-5279-8108-4b5018357645/ambient-voile.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/abc68136-b767-5aaa-8a21-e77fc19ee222/ambient-voile.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/e65c2451-4f68-5442-9aad-ec95c69105c3/ambient-canopy.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/89d70d20-52c4-539f-9548-348d21d07416/ambient-canopy.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/1ea1969a-c1a8-58ef-b5de-9456c7ce393e/ambient-borealis.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/0e1aa2c0-b64f-59c7-bdc6-c1e6fbcd1559/ambient-borealis.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/9ab692ed-7a1b-5dd0-abf6-da80dc4a784a/ambient-prism.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/a933926a-d205-5047-9096-82d7077864a7/ambient-prism.png`,
    ],
    [
      `${PRESENTATION_EMBED_ASSET_BASE}/3e6fb899-2763-54be-bb52-07b41a541fe5/ambient-groove.html`,
      `${PRESENTATION_EMBED_ASSET_BASE}/1cf257fe-43a0-5daa-9c63-6f61f64b50d8/ambient-groove.png`,
    ],
  ]);

export const PRESENTATION_TEMPLATE_EMBED_URLS: readonly string[] =
  Object.freeze([
    ...Object.values(PRESENTATION_TEMPLATE_EMBED_PATHS).map((path) => {
      return `${PRESENTATION_EMBED_ASSET_BASE}/${path}`;
    }),
    ...historicalPresentationCovers.keys(),
  ]);

export const ILLUSTRATION_ASSET_BASE =
  "https://static.vm0.io/vm0/artifact-templates/illustration/assets";

export const ILLUSTRATION_REF_ASSET_PATHS: Readonly<Record<string, string>> =
  Object.freeze({
    "refs/swiss-modernism-poster/ref-alpine-express.png":
      "62d9162d-efaf-4f61-8766-a1b14a006c90/ref-alpine-express.png",
    "refs/bauhaus-poster/ref-full-sail.png":
      "2f5bb545-a14f-4f7f-99c3-74563e3d26b0/ref-full-sail.png",
    "refs/brutalist-design-poster/ref-defy-gravity.png":
      "47acf726-2056-43d1-993e-5cd17ca6d0a8/ref-defy-gravity.png",
    "refs/risograph-poster/ref-lost-in-sound.png":
      "cdb31ffd-c01d-4d3c-8362-3e802e63f50b/ref-lost-in-sound.png",
    "refs/art-deco-poster/ref-ocean-queen.png":
      "2710c4a5-0a61-4dde-ad95-8050fa6f4172/ref-ocean-queen.png",
    "refs/mid-century-modern-poster/ref-the-good-life.png":
      "db8fc962-61f4-46bc-987f-ad5b3abaedc6/ref-the-good-life.png",
    "refs/punk-collage-poster/ref-cut-loose.png":
      "79d4fcf1-7272-499a-992d-da9fedaf0adf/ref-cut-loose.png",
    "refs/pop-art-poster/ref-zest.png":
      "79d389f7-f1d8-420b-815a-8fa401f5564d/ref-zest.png",
    "refs/japanese-minimalism-poster/ref-one-bowl.png":
      "726498d2-810e-44e3-973f-66f0e1d09428/ref-one-bowl.png",
    "refs/ukiyo-e-poster/ref-red-sail.png":
      "6b488f69-12d5-4d03-8e89-1b6ad7b8043e/ref-red-sail.png",
    "refs/surrealism-poster/ref-elsewhere.png":
      "404a2a12-774d-473a-b84f-f6101d44d5af/ref-elsewhere.png",
    "refs/dark-gothic-poster/ref-nocturne.png":
      "30ec565f-9b84-4fe6-a1a8-4d1f0a39bbb3/ref-nocturne.png",
    "refs/kinetic-type-poster/ref-speed.png":
      "23d08062-a827-4625-9354-18c09b7fd96d/ref-speed.png",
    "refs/cyanotype-poster/ref-fern-studies.png":
      "f52731e8-ce1c-45e7-9ca3-e0f94733819e/ref-fern-studies.png",
    "refs/exploded-view/ref-watch-movement.png":
      "cdc1e5e0-8a85-4fa4-bc17-ebac6c63084e/ref-watch-movement.png",
    "refs/technical-blueprint/ref-lunar-rover.png":
      "d6e48bef-dde6-408c-aab8-d8021508b256/ref-lunar-rover.png",
    "refs/wireframe-3d/ref-rail-interchange.png":
      "9385d017-ac6e-4e94-94ed-8efb6e9baa3e/ref-rail-interchange.png",
    "refs/cutaway-view/ref-polar-research-ship.png":
      "1376d0ce-8986-4d39-ad8c-ff7c792f57bd/ref-polar-research-ship.png",
    "refs/flow-visualization/ref-slipstream.png":
      "3f7d9c61-c141-42d3-9358-dd85f99eae4e/ref-slipstream.png",
    "refs/point-cloud/ref-sailboat.png":
      "b2fd9314-8fe6-4371-908d-c5732677b9aa/ref-sailboat.png",
    "refs/clay-render/ref-coupe.png":
      "b057fdf9-e921-4317-9d57-69a07128a6dc/ref-coupe.png",
    "refs/x-ray-view/ref-film-camera.png":
      "98eac2cd-ae86-43d3-84bf-f79b7878d855/ref-film-camera.png",
    "refs/parametric-design/ref-pavilion.png":
      "bcad46de-38c6-4d23-87bb-dbccab86c560/ref-pavilion.png",
    "refs/low-poly/ref-fox.png":
      "230dcfd0-0bcb-4746-9d12-28ecf674991a/ref-fox.png",
    "refs/voxel-art/voxel-art-lunar.png":
      "5df255f4-d6ee-4576-9820-bd84beb9909b/voxel-art-lunar.png",
    "refs/topographic-map/ref-alpine-lake.png":
      "9a9cdab9-da5f-4d4f-a0de-950a6ba9be72/ref-alpine-lake.png",
    "refs/precision-minimalism/ref-camera.png":
      "5f094ec7-03b4-4593-826a-f1eaf261a3d4/ref-camera.png",
    "refs/functional-design/ref-table-radio.png":
      "98b4d8ee-a5b4-4845-8687-887bb629916b/ref-table-radio.png",
    "refs/glassmorphism/ref-glass-player.png":
      "e69939e6-292a-4e88-a556-10c2076146b6/ref-glass-player.png",
    "refs/cyber-minimalism/ref-concept-car.png":
      "adee8a76-6da4-40f2-a2be-d857a7b656a8/ref-concept-car.png",
    "refs/screen-print/ref-coastal-egret.png":
      "3c880b6e-943f-4281-a3b7-4571971e08c4/ref-coastal-egret.png",
    "refs/liquid-metal/liquid-metal.png":
      "5f7dfdda-6a48-48d7-ae0e-dd70bd962632/liquid-metal.png",
    "refs/anodized-aluminium/anodized-aluminium.png":
      "53062112-ee44-48e9-ab38-638be616b7aa/anodized-aluminium.png",
    "refs/brushed-metal/brushed-metal.png":
      "ba61bbb7-e143-4c1d-8fcf-b32f67adb51c/brushed-metal.png",
    "refs/glazed-ceramic/glazed-ceramic.png":
      "6e79a7d6-9e2e-44d8-9f6d-7c460d8c15b9/glazed-ceramic.png",
    "refs/translucent-resin/translucent-resin.png":
      "f1217676-bddd-4090-b78f-3feb582937cb/translucent-resin.png",
    "refs/fluted-glass/fluted-glass.png":
      "fc4d8dd1-9301-4995-850c-ec0cac6fa5c4/fluted-glass.png",
    "refs/soft-textile/soft-textile.png":
      "930a50c6-d2a7-431a-a758-9c0e8a1fa083/soft-textile.png",
    "refs/carbon-fiber/carbon-fiber.png":
      "823300f6-2227-4309-baf3-437b903eeeb8/carbon-fiber.png",
    "refs/natural-wood/ref-natural-wood-cube.png":
      "bac6b212-d394-4645-8097-b8c38ad525e1/ref-natural-wood-cube.png",
    "refs/grained-leather/ref-grained-leather-cube.png":
      "82c0c284-ac0c-4fa0-b2f1-a2408db5d53f/ref-grained-leather-cube.png",
    "refs/frosted-glass/ref-frosted-glass-cube.png":
      "85acd47f-1046-4763-a48a-94017c1305fb/ref-frosted-glass-cube.png",
    "refs/silk-satin/ref-silk-satin-cube.png":
      "0c8c8f95-e48b-4ada-ae20-5bdb33df2279/ref-silk-satin-cube.png",
    "refs/pearlescent-finish/ref-pearlescent-finish-cube.png":
      "d18ceb12-2ed3-4b21-96d1-f503681f5da9/ref-pearlescent-finish-cube.png",
    "refs/embossed-paper/ref-embossed-paper-cube.png":
      "ce811adb-c8b8-4f4f-9529-4dea84adcd2e/ref-embossed-paper-cube.png",
    "refs/emboss-deboss/ref-sleeping-cat-ivory.jpg":
      "a02bb092-3077-4912-a5be-58d940a0e993/ref-sleeping-cat-ivory.jpg",
    "refs/emboss-deboss/ref-beyond-ivory.jpg":
      "7d58d19d-7af8-40bb-8fc6-d0e19854ae77/ref-beyond-ivory.jpg",
    "refs/emboss-deboss/ref-wind-space-blush.jpg":
      "8e2f9926-14bd-459d-b2b1-5b06569b4f9e/ref-wind-space-blush.jpg",
    "refs/cozy-parlor/ref-frog-letters.jpg":
      "03982053-3118-403a-88db-7888b76dca20/ref-frog-letters.jpg",
    "refs/cozy-parlor/ref-hedgehog-records.jpg":
      "2467a4e3-7ae7-4fa7-8afd-94816ef138f7/ref-hedgehog-records.jpg",
    "refs/cozy-parlor/ref-mouse-baker.jpg":
      "ea8c05d3-5b8f-4f15-9df6-b9a922e39fcd/ref-mouse-baker.jpg",
    "refs/cozy-parlor/ref-otter-painter.jpg":
      "b6436d4e-6b77-4ca4-8b34-018ad82c543b/ref-otter-painter.jpg",
    "refs/crowd-ink/anchor.png":
      "d7c41a80-d95e-46f2-b4df-40a6fbd51881/anchor.png",
    "refs/crowd-ink/sample-cafe.png":
      "a6b49737-91a2-404c-bb3a-74acb588efd8/sample-cafe.png",
    "refs/crowd-ink/sample-office.png":
      "524fd8ba-66eb-4da8-8c82-a184affe3960/sample-office.png",
    "refs/crowd-ink/sample-picnic.png":
      "3ed9f72f-fb70-433f-9b58-675eb592767e/sample-picnic.png",
    "refs/crowd-ink/sample-subway.png":
      "5614f816-0524-437f-a5f8-4966cec2929b/sample-subway.png",
    "refs/editorial-flatfolk/ref-alpine.png":
      "34acbd1a-8633-478c-ac6c-a4cee0a26324/ref-alpine.png",
    "refs/editorial-flatfolk/ref-harbor.png":
      "0e91e2f6-2147-4b33-a034-2efb3d834cf4/ref-harbor.png",
    "refs/editorial-flatfolk/ref-park.png":
      "d1e7603c-66ad-4f42-94b4-d3eff6660061/ref-park.png",
    "refs/endpaper/ref-butter-birds-l3.png":
      "ce707dcb-7a69-46d2-be8f-2e78d6eaded7/ref-butter-birds-l3.png",
    "refs/endpaper/ref-cobalt-sea-l3.png":
      "4f98961a-643a-4bea-bafd-6f4ed24cb71f/ref-cobalt-sea-l3.png",
    "refs/endpaper/ref-mossy-teal-cats-l2.png":
      "e78941dc-c179-44e7-b118-2d7c1b5cf214/ref-mossy-teal-cats-l2.png",
    "refs/endpaper/ref-plum-foxes-l2.png":
      "f06ba5e9-5ef0-4274-be56-dcc8995ec103/ref-plum-foxes-l2.png",
    "refs/endpaper/ref-slate-houseplants-l2.png":
      "4ab546ed-7fbf-4888-add3-9d6aac92d7d0/ref-slate-houseplants-l2.png",
    "refs/flat-poster/ref-lightbulb-sky-thinkbigger.png":
      "cbd54115-c2c3-492d-aefc-dfcd2954e3b7/ref-lightbulb-sky-thinkbigger.png",
    "refs/flat-poster/ref-magnifier-mustard-lookcloser.png":
      "af37f430-5bde-40a8-8d81-8733eb3462c9/ref-magnifier-mustard-lookcloser.png",
    "refs/flat-poster/ref-mountain-rose-reachhigher.png":
      "e4842d84-8c94-4e67-a0b0-d1b49841f609/ref-mountain-rose-reachhigher.png",
    "refs/flat-poster/ref-robot-yellow-aiteammate.png":
      "dbcd0941-0066-4ce1-92b9-f59477d72a05/ref-robot-yellow-aiteammate.png",
    "refs/flat-poster/ref-rocket-coral-shipfaster.png":
      "58b8a1f3-0ab2-4937-a7b3-8b3c4f14ae22/ref-rocket-coral-shipfaster.png",
    "refs/flat-poster/ref-shield-sage-alwayson.png":
      "ac81f77b-9e0a-427b-830b-f6769899b9bc/ref-shield-sage-alwayson.png",
    "refs/flat-poster/ref-teacup-lavender-takeabeat.png":
      "4074e795-dde6-4a2d-a47c-454f2e497f31/ref-teacup-lavender-takeabeat.png",
    "refs/folk-muse/ref-canonical.png":
      "ae0b2abc-a73f-4ebb-a3f1-74aece4a3819/ref-canonical.png",
    "refs/folk-muse/ref-sunset-dove.png":
      "7ecd9aef-7ae1-46cc-a883-f1966ad11357/ref-sunset-dove.png",
    "refs/folk-muse/ref-tropical-butterfly.png":
      "4738899c-de7c-43b9-8e02-58ff668abfb2/ref-tropical-butterfly.png",
    "refs/folk-muse/ref-winter-cat.png":
      "d2d649cf-06f4-4572-8789-7fc543660507/ref-winter-cat.png",
    "refs/folk-storybook/ref-chill-tussle.jpg":
      "db4d4ae6-2e10-4b8e-86c6-8fdc2d9d45dc/ref-chill-tussle.jpg",
    "refs/folk-storybook/ref-puzzle.jpg":
      "6825058e-9a8b-465d-9b59-3d4bd36349b9/ref-puzzle.jpg",
    "refs/folk-storybook/ref-reading-nook.jpg":
      "045ba54a-8a7e-452f-9b5a-96fa727bd46a/ref-reading-nook.jpg",
    "refs/grain-poster/ref-bench-sunsetcoral-l2-pair.png":
      "303ce995-e8a0-4916-8aff-af2a269af9be/ref-bench-sunsetcoral-l2-pair.png",
    "refs/grain-poster/ref-cafe-cooldawn-l2-solo.png":
      "a356e5b4-5aa4-47e1-bb03-63c7c939db3d/ref-cafe-cooldawn-l2-solo.png",
    "refs/grain-poster/ref-dogwalker-forestgreen-l1-solo.png":
      "a24cfc2d-072e-4045-9d9b-7cd103e144c1/ref-dogwalker-forestgreen-l1-solo.png",
    "refs/grain-poster/ref-guitar-twilight-l1-solo.png":
      "fe1fcd12-afd8-4199-8b6b-39e307160f10/ref-guitar-twilight-l1-solo.png",
    "refs/grain-poster/ref-skateboard-cooldawn-l1-solo.png":
      "06e37fc6-9a6a-467d-b4b5-88abafd95fb6/ref-skateboard-cooldawn-l1-solo.png",
    "refs/grain-poster/ref-sunhat-sunsetcoral-l1-solo.png":
      "e97eda11-aeb5-4f97-8e21-b7368fe78b32/ref-sunhat-sunsetcoral-l1-solo.png",
    "refs/grain-poster/ref-twilightdesk-twilight-l3-solo.png":
      "fd69b40d-b616-48e9-88e1-20fa75d098f8/ref-twilightdesk-twilight-l3-solo.png",
    "refs/grainy-duotone/ref-balloons-navy-peach-l3.png":
      "d02b846f-2c93-44b6-a5bb-aa92a38d187d/ref-balloons-navy-peach-l3.png",
    "refs/grainy-duotone/ref-ladder-burgundy-pink-l2.png":
      "ff9caf48-1ce2-4d0e-b0b4-7a182c29e05f/ref-ladder-burgundy-pink-l2.png",
    "refs/grainy-duotone/ref-launch-pennant-1.png":
      "80cc238d-e265-4572-821e-55de056f86b8/ref-launch-pennant-1.png",
    "refs/grainy-duotone/ref-launch-pennant-2.png":
      "455c76d4-6bde-48ab-b09b-ee515820842c/ref-launch-pennant-2.png",
    "refs/grainy-duotone/ref-launch-pennant-3.png":
      "d1f61bf6-ca9d-47da-99f0-ecca26e98e60/ref-launch-pennant-3.png",
    "refs/grainy-duotone/ref-magnifier-lavender-mustard-l2.png":
      "4014cc28-4c70-40ce-b064-273110d755d0/ref-magnifier-lavender-mustard-l2.png",
    "refs/grainy-duotone/ref-sprout-sage-coral-l1.png":
      "45bc11dd-e170-4648-9da1-9b857b9ba580/ref-sprout-sage-coral-l1.png",
    "refs/iberian-vignette/ref-l1-manana.png":
      "f2468abc-cc1f-400e-904f-51c347d6d6a9/ref-l1-manana.png",
    "refs/iberian-vignette/ref-l2-cafe.png":
      "62dae763-a448-4633-a8db-5f0dcf7275d7/ref-l2-cafe.png",
    "refs/iberian-vignette/ref-l2-ritmo.png":
      "11a11d62-1c25-4878-960f-516c50000f3c/ref-l2-ritmo.png",
    "refs/iberian-vignette/ref-l3-familia.png":
      "2a924927-8fdc-4206-a248-c58f8f62005f/ref-l3-familia.png",
    "refs/ink-mascot/ref-branding-mint.png":
      "a16903ff-ba02-40d9-b31e-2d71982dbe5e/ref-branding-mint.png",
    "refs/ink-mascot/ref-content-terracotta.png":
      "45a3afef-123f-4814-96b5-bedb5d6c19e5/ref-content-terracotta.png",
    "refs/ink-mascot/ref-conversion-sage.png":
      "fe2841d0-3be1-4a1e-8a70-8352a070ef92/ref-conversion-sage.png",
    "refs/ink-mascot/ref-email-lavender.png":
      "6f4ad9da-9af3-4b70-a811-518817cbc03e/ref-email-lavender.png",
    "refs/ink-mascot/ref-growth-forest.png":
      "10f34cdf-de0d-4c1f-acaf-cd9c25c17a27/ref-growth-forest.png",
    "refs/ink-mascot/ref-launch-tangerine.png":
      "75f29fd8-4ac4-446f-8ba6-e48edb82473d/ref-launch-tangerine.png",
    "refs/ink-mascot/ref-loyalty-plum.png":
      "4c9f2530-1efe-4026-a9ce-8213f27c987b/ref-loyalty-plum.png",
    "refs/ink-mascot/ref-seo-coral.png":
      "5c75119b-da55-4528-8ff7-53bc7616bfc4/ref-seo-coral.png",
    "refs/ink-storefront/ref-l1-lupo.png":
      "6723fa07-1951-428e-a961-6ea5f8498776/ref-l1-lupo.png",
    "refs/ink-storefront/ref-l1-petit-pain.png":
      "0990f996-ca32-4c1e-b086-cf66d6d35ea6/ref-l1-petit-pain.png",
    "refs/ink-storefront/ref-l2-fleur-fern.png":
      "4638ab2a-7540-4938-9342-6a96785c39b6/ref-l2-fleur-fern.png",
    "refs/inkdab/ref-brainstorm-butter-cream-rich.png":
      "69b51b63-6f35-4065-94f5-b6399f42e779/ref-brainstorm-butter-cream-rich.png",
    "refs/inkdab/ref-calling-blue-light.png":
      "74316ebe-505d-4dc0-94a6-f0c0280fd934/ref-calling-blue-light.png",
    "refs/inkdab/ref-handoff-dusty-pink.png":
      "52911b07-baf9-4777-82c6-1b723ae8daae/ref-handoff-dusty-pink.png",
    "refs/inkdab/ref-pitch-blue.png":
      "308fbe8e-051b-414a-9be3-40dd5174fc3e/ref-pitch-blue.png",
    "refs/inkdab/ref-reading-lavender-rich.png":
      "7a9351df-62fe-410d-8938-572742ab1fbe/ref-reading-lavender-rich.png",
    "refs/inkstomp/ref-climb-climb.png":
      "bd18e3ee-5f17-47b1-885d-71c9a4eb8770/ref-climb-climb.png",
    "refs/inkstomp/ref-crunchy-cricket.png":
      "a04f61d7-56fb-4213-b587-501d23bf0cea/ref-crunchy-cricket.png",
    "refs/inkstomp/ref-greasy-griddle.png":
      "5d49301d-3dc6-4298-8dea-1c1129ebdeef/ref-greasy-griddle.png",
    "refs/inkstomp/ref-jolly-jalapeno.png":
      "dabaab5f-d480-4dd5-aa12-59c29185062f/ref-jolly-jalapeno.png",
    "refs/inkstomp/ref-pocket-plum.png":
      "280e2782-50b4-42d7-8d64-8e17c63d8ef9/ref-pocket-plum.png",
    "refs/inkstomp/ref-quiet-quitter.png":
      "928239cf-52a1-41f3-a01c-d19ba0f9d628/ref-quiet-quitter.png",
    "refs/inkstomp/ref-rocket-roach.png":
      "2b7b8ce1-5cc3-42c6-b699-b73a12172b24/ref-rocket-roach.png",
    "refs/inkstomp/ref-turbo-tofu.png":
      "5ee79599-3e9f-466c-904a-695b37abe14f/ref-turbo-tofu.png",
    "refs/iso-scene/blue-city-construction.png":
      "0ba14b24-74fa-4953-98ec-1bf0d6326705/blue-city-construction.png",
    "refs/iso-scene/coral-hanging-garden.png":
      "eff3b4d8-1279-4540-a23c-72ab74ff60a7/coral-hanging-garden.png",
    "refs/iso-scene/sky-castle.png":
      "1604e46a-2bf9-4664-85c1-9991f634901d/sky-castle.png",
    "refs/iso-scene/yellow-floating-island-park.png":
      "3ebb7c87-5411-41ea-89cd-8a49cc676dec/yellow-floating-island-park.png",
    "refs/jade-blockprint/ref-cobalt-ship-l2.png":
      "105b7927-8114-4537-b3eb-6b5afed28751/ref-cobalt-ship-l2.png",
    "refs/jade-blockprint/ref-coral-turntable-l1.png":
      "7f049e9f-351f-4e57-923a-80fadf320d47/ref-coral-turntable-l1.png",
    "refs/jade-blockprint/ref-mustard-monstera-l1.png":
      "b73af11f-17c5-4392-9c0d-3f065ab3a7cd/ref-mustard-monstera-l1.png",
    "refs/jade-blockprint/ref-rose-perfume-l2.png":
      "5af0b018-e607-4a78-9c20-bedadbe2a562/ref-rose-perfume-l2.png",
    "refs/jade-blockprint/ref-sage-sprout-l1.png":
      "a1ce6abf-3823-4b00-9fbd-f03b0a1f338f/ref-sage-sprout-l1.png",
    "refs/jade-blockprint/ref-sage-teapot-l1.png":
      "7622f65a-6ef2-4a80-af36-df929b0bcc07/ref-sage-teapot-l1.png",
    "refs/jade-blockprint/ref-slate-pen-notebook-l2.png":
      "0e62d94c-93ef-4d3a-93c0-8740107c844a/ref-slate-pen-notebook-l2.png",
    "refs/jade-blockprint/ref-terracotta-pitcher-l2.png":
      "686886ff-a72b-447a-8027-d9fb396438be/ref-terracotta-pitcher-l2.png",
    "refs/light-pop-portrait/ref-laughing-girl-braids-magenta.png":
      "d5e3be91-b682-417c-b2fa-a2d9d7930d29/ref-laughing-girl-braids-magenta.png",
    "refs/light-pop-portrait/ref-sleepy-girl-bunny-peach.png":
      "50061e64-b43f-4a80-84ff-08460b997db3/ref-sleepy-girl-bunny-peach.png",
    "refs/light-pop-portrait/ref-sly-boy-popsicle-lavender.png":
      "40347905-7f67-48a5-b52c-5b1f0c140c97/ref-sly-boy-popsicle-lavender.png",
    "refs/light-pop-portrait/ref-surprised-boy-frog-mint.png":
      "8838de52-83fa-417f-b0ed-958086792f8c/ref-surprised-boy-frog-mint.png",
    "refs/light-pop-portrait/ref-yellowhat-mushroom-cobalt.png":
      "d1046fdb-418f-4c98-9308-bb96f0063bb0/ref-yellowhat-mushroom-cobalt.png",
    "refs/light-pop-portrait/ref-zen-kid-bird-teal.png":
      "4de21e05-47b8-4b5e-8385-993d616fb1dc/ref-zen-kid-bird-teal.png",
    "refs/loose-contour/ref-l1-mustard-hand.png":
      "e0ef3f95-d7db-4034-97e3-63fbf4586e42/ref-l1-mustard-hand.png",
    "refs/loose-contour/ref-l2-blue-laptop.png":
      "ff8a4838-974e-497c-91a5-2ce6d9fe61f6/ref-l2-blue-laptop.png",
    "refs/loose-contour/ref-l2-coral-envelope.png":
      "11f1cd73-7771-4963-a33c-eaf37528f413/ref-l2-coral-envelope.png",
    "refs/loose-contour/ref-l2-coral-twohands.png":
      "803e3715-c86f-4390-a1e0-a600acaf9b2e/ref-l2-coral-twohands.png",
    "refs/loose-contour/ref-l3-balanced-vignette.png":
      "970da081-2817-491b-91e9-faa2ce18e73b/ref-l3-balanced-vignette.png",
    "refs/mellow-pop/ref-coral-leaf-hug.png":
      "2d04dac1-6c3d-4d28-a369-846373695eb7/ref-coral-leaf-hug.png",
    "refs/mellow-pop/ref-coral-lilypad-path-l3.png":
      "fc588265-b9ca-43fc-8672-65351701b410/ref-coral-lilypad-path-l3.png",
    "refs/mellow-pop/ref-indigo-sticky-moon-l3.png":
      "37c75806-951a-411c-8fe9-e20b2988b5ca/ref-indigo-sticky-moon-l3.png",
    "refs/mellow-pop/ref-lavender-shell-soundwaves-l3.png":
      "fc512536-b370-4af7-906a-4e590aacaa0a/ref-lavender-shell-soundwaves-l3.png",
    "refs/mellow-pop/ref-lavender-tulip-l2.png":
      "8e8ac32f-ca81-43ac-839c-4d6ae72036de/ref-lavender-tulip-l2.png",
    "refs/mellow-pop/ref-mint-open-book-l2.png":
      "487d5b3c-ef63-4e5f-8af1-3d4a849a9091/ref-mint-open-book-l2.png",
    "refs/mellow-pop/ref-periwinkle-phone-l1.png":
      "215178df-bca9-4c99-8451-5a5f53e279c4/ref-periwinkle-phone-l1.png",
    "refs/mellow-pop/ref-yellow-garden-butterflies-l3.png":
      "7e71b281-eb87-4bfe-bb96-cf0a3f66d33a/ref-yellow-garden-butterflies-l3.png",
    "refs/mellow-pop/ref-yellow-lightbulb-l1.png":
      "89e40858-4023-4210-b222-413a2717511d/ref-yellow-lightbulb-l1.png",
    "refs/mosaic-still-life/ref-art-studio.jpg":
      "86d48554-7ce6-420f-9cf1-27767d7d6767/ref-art-studio.jpg",
    "refs/mosaic-still-life/ref-autumn-cottage.jpg":
      "9d129b9b-dd84-40d1-b387-2effe4f6a8bc/ref-autumn-cottage.jpg",
    "refs/mosaic-still-life/ref-beach-picnic.jpg":
      "4afcc2db-c81b-42f0-94db-37b40b2aa786/ref-beach-picnic.jpg",
    "refs/mosaic-still-life/ref-kitchen.jpg":
      "f642e532-972e-4ed2-94bc-66754fa2da95/ref-kitchen.jpg",
    "refs/mosaic-still-life/ref-mediterranean.jpg":
      "87cee726-b222-42c8-b23d-b9e33742f2a9/ref-mediterranean.jpg",
    "refs/mosaic-still-life/ref-moonlit-garden.jpg":
      "76f45eab-66be-4f51-816c-34e1494dce46/ref-moonlit-garden.jpg",
    "refs/mosaic-still-life/ref-reading-nook.jpg":
      "2d9fb866-3b5e-47e4-8f45-28210ef3fd7d/ref-reading-nook.jpg",
    "refs/mosaic-still-life/ref-workshop.jpg":
      "ee358efe-c9f9-44eb-bfb3-d8d7f14ed1c4/ref-workshop.jpg",
    "refs/notion-illustration/ref-candle-lighting.png":
      "31fbcae8-98a6-4f9d-aec1-0fa4c0103e6e/ref-candle-lighting.png",
    "refs/notion-illustration/ref-evening-sketching.png":
      "6a34c410-d6c3-41ec-aea2-961fa51ddb10/ref-evening-sketching.png",
    "refs/notion-illustration/ref-evening-stretch.png":
      "c74fffa1-bc09-4ad8-91d2-180f2d1bc71a/ref-evening-stretch.png",
    "refs/notion-illustration/ref-pouring-tea.png":
      "17788881-068a-42a4-af93-62cbc5667275/ref-pouring-tea.png",
    "refs/notion-illustration/ref-reading-windowseat.png":
      "07127865-ed13-4a04-99e9-b2cbfc89e25f/ref-reading-windowseat.png",
    "refs/op-ed-cover/ref-mind-eye-contact.png":
      "f4728ea8-436c-44be-8aa9-296bc3b57334/ref-mind-eye-contact.png",
    "refs/op-ed-cover/ref-pastrami-full-volume.png":
      "216c9ad3-9d9e-4a16-82b7-0e879a5033f3/ref-pastrami-full-volume.png",
    "refs/op-ed-cover/ref-slowest-bowl.png":
      "4a65356c-2b0d-4256-a09c-9075aba644cf/ref-slowest-bowl.png",
    "refs/painterly-botanical/ref-child-wildflower-sage.png":
      "881e47a0-602f-48ca-9c2e-1423795745db/ref-child-wildflower-sage.png",
    "refs/painterly-botanical/ref-curled-up-peach-coral.png":
      "15aad0c4-3a85-4cbb-ba74-095d806760a5/ref-curled-up-peach-coral.png",
    "refs/painterly-botanical/ref-from-behind-sepia.png":
      "f9d7bbdc-5449-4d7d-a0c3-5dfd337bd6c5/ref-from-behind-sepia.png",
    "refs/painterly-botanical/ref-lotus-dusty-blue.png":
      "b4acaf29-4193-4e1f-acd4-397458b230df/ref-lotus-dusty-blue.png",
    "refs/painterly-botanical/ref-magnolia-emerald-ivory.png":
      "c5da2dff-3352-4da8-951d-eca639fb1569/ref-magnolia-emerald-ivory.png",
    "refs/painterly-botanical/ref-sunflower-sand.png":
      "4f0860dc-19fe-4497-97c4-72f1cdffa1b1/ref-sunflower-sand.png",
    "refs/painterly-botanical/ref-wisteria-lavender.png":
      "d080f0d3-f9da-431b-ba83-88eadba89d1b/ref-wisteria-lavender.png",
    "refs/painterly-botanical/ref-young-man-monstera.png":
      "ecf33b75-1068-4be9-9064-b14a48042320/ref-young-man-monstera.png",
    "refs/papernook/ref-anchor.png":
      "abb8aa87-304f-42bd-a9e5-8bf3817d6a69/ref-anchor.png",
    "refs/papernook/ref-barista.png":
      "17ce8e66-15b0-4ac0-bced-45b73a75dcc1/ref-barista.png",
    "refs/papernook/ref-engineer.png":
      "6ca628ba-4c7e-40fc-82d4-5c128f91f65d/ref-engineer.png",
    "refs/papernook/ref-meditation.png":
      "e3a39662-1710-4aa1-b805-598bc8d890d1/ref-meditation.png",
    "refs/papernook/ref-researcher.png":
      "a99ec11e-f707-497a-bebb-63cdb4c4a30f/ref-researcher.png",
    "refs/postcard-illustration/ref-sensoji.png":
      "c253d888-dc7a-4640-8383-79bef9343f23/ref-sensoji.png",
    "refs/postcard-illustration/ref-shibuya.png":
      "42971230-1487-4f61-af41-ba0c9a64c70e/ref-shibuya.png",
    "refs/riso-relic/ref-alarm-clock-tomato-wakeup.png":
      "c021c710-677b-4673-a1ee-ab168b8eb668/ref-alarm-clock-tomato-wakeup.png",
    "refs/riso-relic/ref-boombox-magenta-playloud.png":
      "8382e4e9-6e75-4fe4-8b6d-0fb7fad6e3a1/ref-boombox-magenta-playloud.png",
    "refs/riso-relic/ref-cassette-violet-mixtape.png":
      "78c5f7f2-f9bc-45c6-b917-67313c3b2f74/ref-cassette-violet-mixtape.png",
    "refs/riso-relic/ref-polaroid-sky-saycheese.png":
      "a24b583b-a545-4473-8a3e-23f301571e5c/ref-polaroid-sky-saycheese.png",
    "refs/riso-relic/ref-rotary-phone-mustard-ringring.png":
      "442b660f-ba80-47db-a98c-8322d7be2294/ref-rotary-phone-mustard-ringring.png",
    "refs/shadow-pop/ref-berry-record-l1.png":
      "634c126f-b21f-4d61-a97f-583bd5d0226c/ref-berry-record-l1.png",
    "refs/shadow-pop/ref-citrus-coffee-l3.png":
      "a4bc8084-ed7a-4acd-8ee7-949db18db919/ref-citrus-coffee-l3.png",
    "refs/shadow-pop/ref-citrus-suitcase-l3-transparent.png":
      "07a92c62-6133-4757-98ca-277c1f72184a/ref-citrus-suitcase-l3-transparent.png",
    "refs/shadow-pop/ref-default-mail-l2.png":
      "e02fe878-5702-4a68-8b4c-82acaba3a8b2/ref-default-mail-l2.png",
    "refs/shadow-pop/ref-tropical-plant-l2.png":
      "9ebb37dd-3500-4af0-9688-fe5a1901b4b5/ref-tropical-plant-l2.png",
    "refs/soft-vector/ref-bike-lime.png":
      "22708177-11bf-487c-b7d2-27f58f1523c9/ref-bike-lime.png",
    "refs/soft-vector/ref-desk-violet.png":
      "db4c7752-d7de-4b90-ad1e-caa00b3a348f/ref-desk-violet.png",
    "refs/soft-vector/ref-mug-mustard.png":
      "dc49674a-dfc3-42e5-a7a5-15a1d5c5758e/ref-mug-mustard.png",
    "refs/sticker-sheet/ref-desk.jpg":
      "3f7e4ef5-4b6b-44ed-8705-1aaf04f5a22a/ref-desk.jpg",
    "refs/sticker-sheet/ref-kitchen.jpg":
      "725ad48d-831a-4f6b-9fc0-a6a8b419610d/ref-kitchen.jpg",
    "refs/sticker-sheet/ref-plants.jpg":
      "37971d40-21b9-4427-b4cf-e139aa462783/ref-plants.jpg",
    "refs/sticker-sheet/ref-travel.jpg":
      "dc8fb342-a90a-4511-8954-1598b175e34a/ref-travel.jpg",
    "refs/sunlit-gouache/ref-bookshop-interior.jpg":
      "bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg",
    "refs/sunlit-gouache/ref-cafe-terrace.jpg":
      "5ccf8eca-3f37-4598-ae00-045e4ed7532c/ref-cafe-terrace.jpg",
    "refs/sunlit-gouache/ref-market-arcade.jpg":
      "0739d94c-0b6e-465c-9f53-9cc9a74296ec/ref-market-arcade.jpg",
    "refs/sunlit-gouache/ref-temple-courtyard.jpg":
      "d03acdc5-8bd5-41d0-8574-801fbbbb4af4/ref-temple-courtyard.jpg",
    "refs/sunlit-gouache/ref-tram-stop.jpg":
      "33e80135-0bca-4f22-9682-60a3803f5939/ref-tram-stop.jpg",
    "refs/tiny-wanderer/varA.jpg":
      "d27f7982-f692-4724-9a68-f0c796b9d271/varA.jpg",
    "refs/tiny-wanderer/varB.jpg":
      "7807e3f5-0239-4996-ba14-90e434c6e124/varB.jpg",
    "refs/tiny-wanderer/varC.jpg":
      "695a67ad-099c-4262-ab36-bacebc37e8c1/varC.jpg",
    "refs/tiny-wanderer/varD.jpg":
      "11f9046a-4245-4988-a6e7-93545f69c1db/varD.jpg",
  });

export const ILLUSTRATION_TEMPLATE_PREVIEW_URLS: readonly string[] =
  Object.freeze(
    Object.values(ILLUSTRATION_REF_ASSET_PATHS).map((path) => {
      return `${ILLUSTRATION_ASSET_BASE}/${path}`;
    }),
  );
