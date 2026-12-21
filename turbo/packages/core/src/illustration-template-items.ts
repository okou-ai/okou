import {
  ILLUSTRATION_ASSET_BASE,
  ILLUSTRATION_REF_ASSET_PATHS,
} from "./official-template-preview-urls";

/**
 * Maps each illustration asset's logical path (e.g. `images/<file>` or
 * `refs/<slug>/<file>`) to its object path under {@link ILLUSTRATION_ASSET_BASE}
 * on the static asset mirror. Static objects keep their content-addressed
 * object path, so the logical path cannot be derived from the URL; resolve with
 * {@link illustrationAssetUrl}.
 */
const ILLUSTRATION_ASSET_PATHS: Record<string, string> = {
  ...ILLUSTRATION_REF_ASSET_PATHS,
  "images/editorial-flatfolk.png":
    "5ccf0d60-b59e-4fe8-8388-1cdb8c5e57d9/editorial-flatfolk.png",
  "images/endpaper.png": "0712c960-8336-4ef5-b6bf-9a6bea30ee6a/endpaper.png",
  "images/flat-poster.png":
    "6e67ff2b-bafb-4ae8-b9f5-ac810e156cad/flat-poster.png",
  "images/folk-muse.png": "ab19110c-bdca-4342-b4ea-81bc9da7f992/folk-muse.png",
  "images/folk-storybook.png":
    "8a061600-29d3-4c1b-a7f8-ed534bb068bb/folk-storybook.png",
  "images/grain-poster.png":
    "b782b0a8-8fc4-4f1a-a5d9-fc8be7cd5eae/grain-poster.png",
  "images/grainy-duotone.png":
    "94e6a6bf-545a-4579-b1ab-672d9ebaadf0/grainy-duotone.png",
  "images/ink-mascot.png":
    "3a32149b-beed-468a-ab95-d7c66161b056/ink-mascot.png",
  "images/inkdab.png": "52f4536c-8bcb-459a-bd9e-db122b587c5a/inkdab.png",
  "images/inkstomp.png": "b4374019-26c4-43dc-ac72-738119dd8aed/inkstomp.png",
  "images/iso-scene.png": "a5584c98-8d92-43f7-a3ce-36d3a50dee70/iso-scene.png",
  "images/light-pop-portrait.png":
    "9380ec74-934d-4a30-a7c4-6b331141ba68/light-pop-portrait.png",
  "images/loose-contour.png":
    "39072bd9-f829-461c-ba9b-df09d0a6536a/loose-contour.png",
  "images/mellow-pop.png":
    "3b032b04-9fa0-4833-a77f-4d583f076cfc/mellow-pop.png",
  "images/mosaic-still-life.png":
    "1c9ac1aa-3b52-4278-a0b5-c9a0b0420fc9/mosaic-still-life.png",
  "images/notion-illustration.png":
    "d99d73e6-55f3-48d8-8382-f1f780839f2f/notion-illustration.png",
  "images/op-ed-cover.png":
    "627e3b90-fdb3-4b2a-a082-0106ebf2f4a0/op-ed-cover.png",
  "images/painterly-botanical.png":
    "d6c7d725-194d-4014-b016-adb6f222ce2a/painterly-botanical.png",
  "images/papernook.png": "7c5403b8-66b8-4767-bf9e-741994fd2d52/papernook.png",
  "images/postcard-illustration.png":
    "ee24ef09-ae82-4dac-b6a0-cf0506498936/postcard-illustration.png",
  "images/riso-relic.png":
    "e7fa57b9-c322-4caa-8dd7-cea841a63c1e/riso-relic.png",
  "images/sticker-sheet.png":
    "a4dcdc0b-a08a-4996-bc13-d7c1a6e4beb2/sticker-sheet.png",
  "images/sunlit-gouache.png":
    "e1479a4d-be2b-4aeb-bfac-5db0fc5d5b88/sunlit-gouache.png",
};

/** Resolve an illustration asset's logical path to its full CDN URL. */
function illustrationAssetUrl(path: string): string {
  const objectPath = ILLUSTRATION_ASSET_PATHS[path];
  if (!objectPath) {
    throw new Error(`Unknown illustration asset path: ${path}`);
  }
  return `${ILLUSTRATION_ASSET_BASE}/${objectPath}`;
}

interface IllustrationStyle {
  slug: string;
  title: string;
  image: string;
  /** Optional path under ASSET_BASE used as the card cover, e.g. "refs/<slug>/<file>". */
  cover?: string;
  width: number;
  height: number;
  refs: readonly string[];
}

const ILLUSTRATION_STYLES: readonly IllustrationStyle[] = [
  {
    slug: "emboss-deboss",
    title: "Emboss & Deboss",
    image: "emboss-deboss.jpg",
    cover: "refs/emboss-deboss/ref-sleeping-cat-ivory.jpg",
    width: 1024,
    height: 1536,
    refs: [
      "ref-sleeping-cat-ivory.jpg",
      "ref-beyond-ivory.jpg",
      "ref-wind-space-blush.jpg",
    ],
  },
  {
    slug: "ink-storefront",
    title: "Ink Storefront",
    image: "ink-storefront.png",
    cover: "refs/ink-storefront/ref-l1-lupo.png",
    width: 1024,
    height: 1536,
    refs: ["ref-l1-lupo.png", "ref-l1-petit-pain.png", "ref-l2-fleur-fern.png"],
  },
  {
    slug: "tiny-wanderer",
    title: "Tiny Wanderer",
    image: "tiny-wanderer.jpg",
    cover: "refs/tiny-wanderer/varA.jpg",
    width: 512,
    height: 768,
    refs: ["varA.jpg", "varB.jpg", "varC.jpg", "varD.jpg"],
  },
  {
    slug: "crowd-ink",
    title: "Crowd Ink",
    image: "crowd-ink.png",
    cover: "refs/crowd-ink/anchor.png",
    width: 1536,
    height: 1024,
    refs: [
      "anchor.png",
      "sample-cafe.png",
      "sample-office.png",
      "sample-picnic.png",
      "sample-subway.png",
    ],
  },
  {
    slug: "cozy-parlor",
    title: "Cozy Parlor",
    image: "cozy-parlor.jpg",
    cover: "refs/cozy-parlor/ref-otter-painter.jpg",
    width: 512,
    height: 768,
    refs: [
      "ref-frog-letters.jpg",
      "ref-hedgehog-records.jpg",
      "ref-mouse-baker.jpg",
      "ref-otter-painter.jpg",
    ],
  },
  {
    slug: "iberian-vignette",
    title: "Iberian Vignette",
    image: "iberian-vignette.png",
    cover: "refs/iberian-vignette/ref-l1-manana.png",
    width: 848,
    height: 1264,
    refs: [
      "ref-l1-manana.png",
      "ref-l2-cafe.png",
      "ref-l2-ritmo.png",
      "ref-l3-familia.png",
    ],
  },
  {
    slug: "shadow-pop",
    title: "Shadow Pop",
    image: "shadow-pop.png",
    cover: "refs/shadow-pop/ref-default-mail-l2.png",
    width: 1024,
    height: 1024,
    refs: [
      "ref-berry-record-l1.png",
      "ref-citrus-coffee-l3.png",
      "ref-citrus-suitcase-l3-transparent.png",
      "ref-default-mail-l2.png",
      "ref-tropical-plant-l2.png",
    ],
  },
  {
    slug: "jade-blockprint",
    title: "Jade Blockprint",
    image: "jade-blockprint.png",
    cover: "refs/jade-blockprint/ref-sage-sprout-l1.png",
    width: 1024,
    height: 1024,
    refs: [
      "ref-cobalt-ship-l2.png",
      "ref-coral-turntable-l1.png",
      "ref-mustard-monstera-l1.png",
      "ref-rose-perfume-l2.png",
      "ref-sage-sprout-l1.png",
      "ref-sage-teapot-l1.png",
      "ref-slate-pen-notebook-l2.png",
      "ref-terracotta-pitcher-l2.png",
    ],
  },
  {
    slug: "loose-contour",
    title: "Loose Contour",
    image: "loose-contour.png",
    width: 1024,
    height: 1024,
    refs: [
      "ref-l1-mustard-hand.png",
      "ref-l2-blue-laptop.png",
      "ref-l2-coral-envelope.png",
      "ref-l2-coral-twohands.png",
      "ref-l3-balanced-vignette.png",
    ],
  },
  {
    slug: "soft-vector",
    title: "Soft Vector",
    image: "soft-vector.png",
    cover: "refs/soft-vector/ref-bike-lime.png",
    width: 1024,
    height: 1024,
    refs: ["ref-bike-lime.png", "ref-desk-violet.png", "ref-mug-mustard.png"],
  },
  {
    slug: "grain-poster",
    title: "Grain Poster",
    image: "grain-poster.png",
    width: 704,
    height: 1472,
    refs: [
      "ref-bench-sunsetcoral-l2-pair.png",
      "ref-cafe-cooldawn-l2-solo.png",
      "ref-dogwalker-forestgreen-l1-solo.png",
      "ref-guitar-twilight-l1-solo.png",
      "ref-skateboard-cooldawn-l1-solo.png",
      "ref-sunhat-sunsetcoral-l1-solo.png",
      "ref-twilightdesk-twilight-l3-solo.png",
    ],
  },
  {
    slug: "sunlit-gouache",
    title: "Sunlit Gouache",
    image: "sunlit-gouache.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-bookshop-interior.jpg",
      "ref-cafe-terrace.jpg",
      "ref-market-arcade.jpg",
      "ref-temple-courtyard.jpg",
      "ref-tram-stop.jpg",
    ],
  },
  {
    slug: "folk-muse",
    title: "Folk Muse",
    image: "folk-muse.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-canonical.png",
      "ref-sunset-dove.png",
      "ref-tropical-butterfly.png",
      "ref-winter-cat.png",
    ],
  },
  {
    slug: "light-pop-portrait",
    title: "Light Pop Portrait",
    image: "light-pop-portrait.png",
    width: 1024,
    height: 1024,
    refs: [
      "ref-laughing-girl-braids-magenta.png",
      "ref-sleepy-girl-bunny-peach.png",
      "ref-sly-boy-popsicle-lavender.png",
      "ref-surprised-boy-frog-mint.png",
      "ref-yellowhat-mushroom-cobalt.png",
      "ref-zen-kid-bird-teal.png",
    ],
  },
  {
    slug: "postcard-illustration",
    title: "Postcard Illustration",
    image: "postcard-illustration.png",
    width: 1024,
    height: 1536,
    refs: ["ref-sensoji.png", "ref-shibuya.png"],
  },
  {
    slug: "mosaic-still-life",
    title: "Mosaic Still Life",
    image: "mosaic-still-life.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-art-studio.jpg",
      "ref-autumn-cottage.jpg",
      "ref-beach-picnic.jpg",
      "ref-kitchen.jpg",
      "ref-mediterranean.jpg",
      "ref-moonlit-garden.jpg",
      "ref-reading-nook.jpg",
      "ref-workshop.jpg",
    ],
  },
  {
    slug: "painterly-botanical",
    title: "Painterly Botanical",
    image: "painterly-botanical.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-child-wildflower-sage.png",
      "ref-curled-up-peach-coral.png",
      "ref-from-behind-sepia.png",
      "ref-lotus-dusty-blue.png",
      "ref-magnolia-emerald-ivory.png",
      "ref-sunflower-sand.png",
      "ref-wisteria-lavender.png",
      "ref-young-man-monstera.png",
    ],
  },
  {
    slug: "op-ed-cover",
    title: "Op-Ed Cover",
    image: "op-ed-cover.png",
    width: 896,
    height: 1152,
    refs: [
      "ref-mind-eye-contact.png",
      "ref-pastrami-full-volume.png",
      "ref-slowest-bowl.png",
    ],
  },
  {
    slug: "endpaper",
    title: "Endpaper",
    image: "endpaper.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-butter-birds-l3.png",
      "ref-cobalt-sea-l3.png",
      "ref-mossy-teal-cats-l2.png",
      "ref-plum-foxes-l2.png",
      "ref-slate-houseplants-l2.png",
    ],
  },
  {
    slug: "inkstomp",
    title: "Inkstomp",
    image: "inkstomp.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-climb-climb.png",
      "ref-crunchy-cricket.png",
      "ref-greasy-griddle.png",
      "ref-jolly-jalapeno.png",
      "ref-pocket-plum.png",
      "ref-quiet-quitter.png",
      "ref-rocket-roach.png",
      "ref-turbo-tofu.png",
    ],
  },
  {
    slug: "mellow-pop",
    title: "Mellow Pop",
    image: "mellow-pop.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-coral-leaf-hug.png",
      "ref-coral-lilypad-path-l3.png",
      "ref-indigo-sticky-moon-l3.png",
      "ref-lavender-shell-soundwaves-l3.png",
      "ref-lavender-tulip-l2.png",
      "ref-mint-open-book-l2.png",
      "ref-periwinkle-phone-l1.png",
      "ref-yellow-garden-butterflies-l3.png",
      "ref-yellow-lightbulb-l1.png",
    ],
  },
  {
    slug: "papernook",
    title: "Papernook",
    image: "papernook.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-anchor.png",
      "ref-barista.png",
      "ref-engineer.png",
      "ref-meditation.png",
      "ref-researcher.png",
    ],
  },
  {
    slug: "ink-mascot",
    title: "Ink Mascot",
    image: "ink-mascot.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-branding-mint.png",
      "ref-content-terracotta.png",
      "ref-conversion-sage.png",
      "ref-email-lavender.png",
      "ref-growth-forest.png",
      "ref-launch-tangerine.png",
      "ref-loyalty-plum.png",
      "ref-seo-coral.png",
    ],
  },
  {
    slug: "riso-relic",
    title: "Riso Relic",
    image: "riso-relic.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-alarm-clock-tomato-wakeup.png",
      "ref-boombox-magenta-playloud.png",
      "ref-cassette-violet-mixtape.png",
      "ref-polaroid-sky-saycheese.png",
      "ref-rotary-phone-mustard-ringring.png",
    ],
  },
  {
    slug: "editorial-flatfolk",
    title: "Editorial Flatfolk",
    image: "editorial-flatfolk.png",
    width: 1024,
    height: 1024,
    refs: ["ref-alpine.png", "ref-harbor.png", "ref-park.png"],
  },
  {
    slug: "flat-poster",
    title: "Flat Poster",
    image: "flat-poster.png",
    width: 1024,
    height: 1536,
    refs: [
      "ref-lightbulb-sky-thinkbigger.png",
      "ref-magnifier-mustard-lookcloser.png",
      "ref-mountain-rose-reachhigher.png",
      "ref-robot-yellow-aiteammate.png",
      "ref-rocket-coral-shipfaster.png",
      "ref-shield-sage-alwayson.png",
      "ref-teacup-lavender-takeabeat.png",
    ],
  },
  {
    slug: "grainy-duotone",
    title: "Grainy Duotone",
    image: "grainy-duotone.png",
    width: 1056,
    height: 992,
    refs: [
      "ref-balloons-navy-peach-l3.png",
      "ref-ladder-burgundy-pink-l2.png",
      "ref-launch-pennant-1.png",
      "ref-launch-pennant-2.png",
      "ref-launch-pennant-3.png",
      "ref-magnifier-lavender-mustard-l2.png",
      "ref-sprout-sage-coral-l1.png",
    ],
  },
  {
    slug: "sticker-sheet",
    title: "Sticker Sheet",
    image: "sticker-sheet.png",
    width: 848,
    height: 1264,
    refs: [
      "ref-desk.jpg",
      "ref-kitchen.jpg",
      "ref-plants.jpg",
      "ref-travel.jpg",
    ],
  },
  {
    slug: "folk-storybook",
    title: "Folk Storybook",
    image: "folk-storybook.png",
    width: 1024,
    height: 1024,
    refs: ["ref-chill-tussle.jpg", "ref-puzzle.jpg", "ref-reading-nook.jpg"],
  },
  {
    slug: "inkdab",
    title: "Inkdab",
    image: "inkdab.png",
    width: 1024,
    height: 1024,
    refs: [
      "ref-brainstorm-butter-cream-rich.png",
      "ref-calling-blue-light.png",
      "ref-handoff-dusty-pink.png",
      "ref-pitch-blue.png",
      "ref-reading-lavender-rich.png",
    ],
  },
  {
    slug: "iso-scene",
    title: "Iso Scene",
    image: "iso-scene.png",
    width: 1024,
    height: 1024,
    refs: [
      "blue-city-construction.png",
      "coral-hanging-garden.png",
      "sky-castle.png",
      "yellow-floating-island-park.png",
    ],
  },
  {
    slug: "notion-illustration",
    title: "Notion Illustration",
    image: "notion-illustration.png",
    width: 1088,
    height: 960,
    refs: [
      "ref-candle-lighting.png",
      "ref-evening-sketching.png",
      "ref-evening-stretch.png",
      "ref-pouring-tea.png",
      "ref-reading-windowseat.png",
    ],
  },
];

const ILLUSTRATION_TEMPLATE_CARD_PREVIEW_IMAGES: Readonly<
  Record<string, string>
> = {
  "swiss-modernism-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/15316df4-6ccd-4369-9705-579a374c8d28/template-card-illustration-swiss-modernism-poster-512.jpg",
  "bauhaus-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/d12998a7-4bbd-479b-8cf3-602ca668f57e/template-card-illustration-bauhaus-poster-512.jpg",
  "brutalist-design-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/01f2935a-bfc2-4aa6-898b-720c9033cc75/template-card-illustration-brutalist-design-poster-512.jpg",
  "risograph-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/78310d30-b4c4-4732-8a5a-0c251c17b7a2/template-card-illustration-risograph-poster-512.jpg",
  "art-deco-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/cfcff588-d28e-48cd-949f-ced1e1e35a1d/template-card-illustration-art-deco-poster-512.jpg",
  "mid-century-modern-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/8cba3432-a55e-41aa-af3d-43d970c4978b/template-card-illustration-mid-century-modern-poster-512.jpg",
  "punk-collage-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/08a24a3a-38ea-46ef-ad15-a0482fd2518c/template-card-illustration-punk-collage-poster-512.jpg",
  "pop-art-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/ec246c3b-8d1a-43e1-be5a-ee39cfb3581c/template-card-illustration-pop-art-poster-512.jpg",
  "japanese-minimalism-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/3f33c1d9-2eb6-4ff5-b1ca-6d39dc764820/template-card-illustration-japanese-minimalism-poster-512.jpg",
  "ukiyo-e-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/ac453a37-bb28-4acc-a581-59c6b681eef2/template-card-illustration-ukiyo-e-poster-512.jpg",
  "surrealism-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b14d550d-a5fa-4c1c-9a9b-209c24f36f86/template-card-illustration-surrealism-poster-512.jpg",
  "dark-gothic-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/9f5c3c15-92b6-448d-a2dd-22f101a93eab/template-card-illustration-dark-gothic-poster-512.jpg",
  "kinetic-type-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/eba8f8b3-2ae0-4fa3-9e1a-1d5a4807a990/template-card-illustration-kinetic-type-poster-512.jpg",
  "cyanotype-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/9e8a8f94-0ea2-4b2c-9da8-7478174e14a0/template-card-illustration-cyanotype-poster-512.jpg",
  "exploded-view":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/50e8a532-f1c8-4a69-9b15-518b94c22a26/template-card-illustration-exploded-view-512.jpg",
  "technical-blueprint":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/1aa37056-e63e-42fe-a00e-5fa0403b82a6/template-card-illustration-technical-blueprint-512.jpg",
  "wireframe-3d":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/834c2ad0-2b76-4357-9bcc-54d8f3646898/template-card-illustration-wireframe-3d-512.jpg",
  "cutaway-view":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c2eb6835-5711-4085-968c-00c02484f613/template-card-illustration-cutaway-view-512.jpg",
  "flow-visualization":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/a70d7591-1c32-4d55-8698-9dc8c125eba8/template-card-illustration-flow-visualization-512.jpg",
  "point-cloud":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/ec6891b1-48a8-4042-a21a-716812030773/template-card-illustration-point-cloud-512.jpg",
  "clay-render":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/27a52d19-30cb-42b6-9cda-0d5fd3e217d9/template-card-illustration-clay-render-512.jpg",
  "x-ray-view":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/57480380-1af3-4537-8a8c-1ee0b52b93b4/template-card-illustration-x-ray-view-512.jpg",
  "parametric-design":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/9cfde663-fe15-4468-a9a8-60ab5e7d98d2/template-card-illustration-parametric-design-512.jpg",
  "low-poly":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/38b1d11d-8548-4219-afdc-8dfe6d7a5683/template-card-illustration-low-poly-512.jpg",
  "voxel-art":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/66aa392e-aa32-4afd-8a59-085145532481/template-card-illustration-voxel-art-512.jpg",
  "topographic-map":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b147f9d5-2a2e-4200-b20e-55135f769a17/template-card-illustration-topographic-map-512.jpg",
  "precision-minimalism":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/4850a5e5-4497-41df-901d-21ffed450191/template-card-illustration-precision-minimalism-512.jpg",
  "functional-design":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/365f6766-a367-43a8-85fd-950975eb1ac5/template-card-illustration-functional-design-512.jpg",
  glassmorphism:
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/475dfa54-92d3-4fa8-817f-c4b5564f1ec6/template-card-illustration-glassmorphism-512.jpg",
  "cyber-minimalism":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/8e031129-9064-4d0b-85aa-27d29c9fa9b9/template-card-illustration-cyber-minimalism-512.jpg",
  "screen-print":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/adc69843-3339-479d-b9f7-2b8f45009bc7/template-card-illustration-screen-print-512.jpg",
  "liquid-metal":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/2fc57805-f872-41ae-af02-7df4477cdc7f/template-card-illustration-liquid-metal-512.jpg",
  "anodized-aluminium":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b2771efb-d08c-4c7b-b755-78d707e49237/template-card-illustration-anodized-aluminium-512.jpg",
  "brushed-metal":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c4bda5ce-63b7-4fbd-8d7e-ec6372833ff8/template-card-illustration-brushed-metal-512.jpg",
  "glazed-ceramic":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/f3f5d18f-efe9-45f4-bb24-6994ff463692/template-card-illustration-glazed-ceramic-512.jpg",
  "translucent-resin":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/49972105-c07e-4c3a-b921-05b06edf2c31/template-card-illustration-translucent-resin-512.jpg",
  "fluted-glass":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/20131f3f-e596-48fd-bcd2-a72848a03356/template-card-illustration-fluted-glass-512.jpg",
  "soft-textile":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/64ec6066-218d-4091-9199-27967539ad23/template-card-illustration-soft-textile-512.jpg",
  "carbon-fiber":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c27a752b-cc93-4a1e-9100-b1bc0abd60c2/template-card-illustration-carbon-fiber-512.jpg",
  "natural-wood":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/e1e347fe-86c6-47ac-8b5e-161a7081c57b/template-card-illustration-natural-wood-512.jpg",
  "grained-leather":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/14229547-e047-42c5-a804-bd200cbdd657/template-card-illustration-grained-leather-512.jpg",
  "frosted-glass":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c0605354-cde1-46f9-bf65-9c53f164375f/template-card-illustration-frosted-glass-512.jpg",
  "silk-satin":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/1cfd3e5a-6fc2-4022-82c9-dc515096e9b7/template-card-illustration-silk-satin-512.jpg",
  "pearlescent-finish":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b32c95d9-05ea-4401-9eb3-ba323d91e47f/template-card-illustration-pearlescent-finish-512.jpg",
  "embossed-paper":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/dafff7e5-a444-4531-90f2-57456011caa3/template-card-illustration-embossed-paper-512.jpg",
  "emboss-deboss":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b64dc676-337a-4b38-9f13-fba4290e33dd/template-card-illustration-emboss-deboss-512.jpg",
  "ink-storefront":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/d3633cfc-bb66-4cf1-9a9b-0c2ac53f12e4/template-card-illustration-ink-storefront-512.jpg",
  "tiny-wanderer":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/139cd332-fe89-4326-aa8f-f7052b745bdf/template-card-illustration-tiny-wanderer-512.jpg",
  "crowd-ink":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c4a91b62-96b1-42d2-bf87-30065da6e5b9/template-card-illustration-crowd-ink-512.jpg",
  "cozy-parlor":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/aa7daace-8fa8-4319-a31a-bb55c8804382/template-card-illustration-cozy-parlor-512.jpg",
  "iberian-vignette":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/952a2f34-9148-49d4-8640-0fd9b6cbdf20/template-card-illustration-iberian-vignette-512.jpg",
  "shadow-pop":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/1ee7e63c-d7fd-4755-a22a-d5be45237afc/template-card-illustration-shadow-pop-512.jpg",
  "jade-blockprint":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/e4d790c1-c249-4dc0-8820-1366caaa3546/template-card-illustration-jade-blockprint-512.jpg",
  "loose-contour":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/fcfc3279-938d-4a5a-842d-c82bd19e96fa/template-card-illustration-loose-contour-512.jpg",
  "soft-vector":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/a3b7eab7-7db1-4630-a441-98a1b3ab7b3e/template-card-illustration-soft-vector-512.jpg",
  "grain-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/696913c7-8743-4033-95ea-203ba6faf294/template-card-illustration-grain-poster-512.jpg",
  "sunlit-gouache":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/ed2d0fe9-5f5c-4aae-bb46-faf132215426/template-card-illustration-sunlit-gouache-512.jpg",
  "folk-muse":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/17eddd70-ef01-4d39-8d70-a0a0393b6eb8/template-card-illustration-folk-muse-512.jpg",
  "light-pop-portrait":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/0ec684e9-2e98-4905-9a25-a32c1de06f22/template-card-illustration-light-pop-portrait-512.jpg",
  "postcard-illustration":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/221efbba-3ed6-4d86-be6e-e6cf6c3d5d57/template-card-illustration-postcard-illustration-512.jpg",
  "mosaic-still-life":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/20c33b1f-66aa-4ceb-89cd-10458e93a086/template-card-illustration-mosaic-still-life-512.jpg",
  "painterly-botanical":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/e054f277-e76c-429e-b88f-a205e8728375/template-card-illustration-painterly-botanical-512.jpg",
  "op-ed-cover":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/6f93b734-20f9-4704-9d32-a5a1229b94a1/template-card-illustration-op-ed-cover-512.jpg",
  endpaper:
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/8e17040a-a5f7-4184-b473-04b55546cbd0/template-card-illustration-endpaper-512.jpg",
  inkstomp:
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/3f873461-5166-43f8-86d9-25d1d6e7cc1f/template-card-illustration-inkstomp-512.jpg",
  "mellow-pop":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/16e05916-3e40-4890-a9a8-5ee968427305/template-card-illustration-mellow-pop-512.jpg",
  papernook:
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/fb7b6c2f-0a5c-4e87-93f9-74a0bdc1533d/template-card-illustration-papernook-512.jpg",
  "ink-mascot":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/13ad3bce-e719-4fa9-93a4-0e44c744091c/template-card-illustration-ink-mascot-512.jpg",
  "riso-relic":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/a1b7f915-b993-4faa-a37e-d870bc8918ab/template-card-illustration-riso-relic-512.jpg",
  "editorial-flatfolk":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/f37b65f3-9db8-4b57-b500-b686596649cf/template-card-illustration-editorial-flatfolk-512.jpg",
  "flat-poster":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/88738b99-22b1-4e3b-8660-a0291c3e8e86/template-card-illustration-flat-poster-512.jpg",
  "grainy-duotone":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/ce3fc7c4-55fe-4edf-8d9a-6b65554ab2bd/template-card-illustration-grainy-duotone-512.jpg",
  "sticker-sheet":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/cc1b556a-afe3-4410-a46a-74431de1c976/template-card-illustration-sticker-sheet-512.jpg",
  "folk-storybook":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/003c7de6-4409-46ec-b6c7-53005e877c7b/template-card-illustration-folk-storybook-512.jpg",
  inkdab:
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/b0f5c0e3-c827-4008-8eee-26b5117051be/template-card-illustration-inkdab-512.jpg",
  "iso-scene":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/2d9fe8aa-637a-4364-b035-cc42052da270/template-card-illustration-iso-scene-512.jpg",
  "notion-illustration":
    "https://static.vm0.io/vm0/artifact-templates/illustration/card-previews/c1faa987-4b22-4594-80ab-0a2335bc6698/template-card-illustration-notion-illustration-512.jpg",
};

export interface IllustrationTemplateItem {
  readonly slug: string;
  readonly title: string;
  readonly illustrationStyleId: string;
  readonly previewImage: string;
  readonly previewImages: readonly string[];
  readonly cardPreviewImage: string;
  /** Intrinsic pixel dimensions of the style's reference frame, used to reserve
   * the card's aspect ratio so the full illustration renders without cropping,
   * letterboxing, or layout shift. */
  readonly width: number;
  readonly height: number;
}

function illustrationPreviewImage(style: IllustrationStyle): string {
  const cover = style.cover ?? `images/${style.image}`;
  return illustrationAssetUrl(cover);
}

function illustrationTemplateCardPreviewImage(
  style: IllustrationStyle,
): string {
  const cardPreviewImage =
    ILLUSTRATION_TEMPLATE_CARD_PREVIEW_IMAGES[style.slug];
  if (!cardPreviewImage) {
    throw new Error(
      `Missing illustration template card preview image: ${style.slug}`,
    );
  }
  return cardPreviewImage;
}

export const ILLUSTRATION_TEMPLATE_ITEMS: readonly IllustrationTemplateItem[] =
  ILLUSTRATION_STYLES.map(illustrationTemplateItem);

const POSTER_REFERENCE_SIZE = { width: 1086, height: 1448 };
const PRODUCT_MATERIAL_IMAGE_SIZE = { width: 1122, height: 1402 };

export const POSTER_TEMPLATE_ITEMS: readonly IllustrationTemplateItem[] = [
  singleReferenceTemplate(
    "swiss-modernism-poster",
    "Swiss Modernism",
    "ref-alpine-express.png",
  ),
  singleReferenceTemplate("bauhaus-poster", "Bauhaus", "ref-full-sail.png"),
  singleReferenceTemplate(
    "brutalist-design-poster",
    "Brutalism",
    "ref-defy-gravity.png",
  ),
  singleReferenceTemplate(
    "risograph-poster",
    "Risograph",
    "ref-lost-in-sound.png",
  ),
  singleReferenceTemplate("art-deco-poster", "Art Deco", "ref-ocean-queen.png"),
  singleReferenceTemplate(
    "mid-century-modern-poster",
    "Mid-Century Modern",
    "ref-the-good-life.png",
  ),
  singleReferenceTemplate(
    "punk-collage-poster",
    "Punk Collage",
    "ref-cut-loose.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "pop-art-poster",
    "Pop Art",
    "ref-zest.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "japanese-minimalism-poster",
    "Japanese Minimalism",
    "ref-one-bowl.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "ukiyo-e-poster",
    "Ukiyo-e",
    "ref-red-sail.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "surrealism-poster",
    "Surrealism",
    "ref-elsewhere.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "dark-gothic-poster",
    "Dark Gothic",
    "ref-nocturne.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "kinetic-type-poster",
    "Kinetic Type",
    "ref-speed.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "cyanotype-poster",
    "Cyanotype",
    "ref-fern-studies.png",
    POSTER_REFERENCE_SIZE,
  ),
  singleReferenceTemplate(
    "screen-print",
    "Screen Print",
    "ref-coastal-egret.png",
    PRODUCT_MATERIAL_IMAGE_SIZE,
  ),
];

const TECHNICAL_IMAGE_SIZE = { width: 1448, height: 1086 };

export const TECHNICAL_IMAGE_TEMPLATE_ITEMS: readonly IllustrationTemplateItem[] =
  [
    singleReferenceTemplate(
      "exploded-view",
      "Exploded View",
      "ref-watch-movement.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "technical-blueprint",
      "Technical Blueprint",
      "ref-lunar-rover.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "wireframe-3d",
      "Wireframe 3D",
      "ref-rail-interchange.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "cutaway-view",
      "Cutaway View",
      "ref-polar-research-ship.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "flow-visualization",
      "Flow Visualization",
      "ref-slipstream.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "point-cloud",
      "Point Cloud",
      "ref-sailboat.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "clay-render",
      "Clay Render",
      "ref-coupe.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "x-ray-view",
      "X-Ray View",
      "ref-film-camera.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "parametric-design",
      "Parametric Design",
      "ref-pavilion.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "low-poly",
      "Low Poly",
      "ref-fox.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "voxel-art",
      "Voxel Art",
      "voxel-art-lunar.png",
      TECHNICAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "topographic-map",
      "Topographic Map",
      "ref-alpine-lake.png",
      TECHNICAL_IMAGE_SIZE,
    ),
  ];

export const PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS: readonly IllustrationTemplateItem[] =
  [
    singleReferenceTemplate(
      "precision-minimalism",
      "Precision Minimalism",
      "ref-camera.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "functional-design",
      "Functional Design",
      "ref-table-radio.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "glassmorphism",
      "Glassmorphism",
      "ref-glass-player.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "cyber-minimalism",
      "Cyber Minimalism",
      "ref-concept-car.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "liquid-metal",
      "Liquid Metal",
      "liquid-metal.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "anodized-aluminium",
      "Anodized Aluminium",
      "anodized-aluminium.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "brushed-metal",
      "Brushed Metal",
      "brushed-metal.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "glazed-ceramic",
      "Glazed Ceramic",
      "glazed-ceramic.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "translucent-resin",
      "Translucent Resin",
      "translucent-resin.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "fluted-glass",
      "Fluted Glass",
      "fluted-glass.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "soft-textile",
      "Soft Textile",
      "soft-textile.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "carbon-fiber",
      "Carbon Fiber",
      "carbon-fiber.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "natural-wood",
      "Natural Wood",
      "ref-natural-wood-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "grained-leather",
      "Grained Leather",
      "ref-grained-leather-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "frosted-glass",
      "Frosted Glass",
      "ref-frosted-glass-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "silk-satin",
      "Silk Satin",
      "ref-silk-satin-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "pearlescent-finish",
      "Pearlescent Finish",
      "ref-pearlescent-finish-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
    singleReferenceTemplate(
      "embossed-paper",
      "Embossed Paper",
      "ref-embossed-paper-cube.png",
      PRODUCT_MATERIAL_IMAGE_SIZE,
    ),
  ];

function singleReferenceTemplate(
  slug: string,
  title: string,
  image: string,
  { width, height } = { width: 1440, height: 1920 },
): IllustrationTemplateItem {
  return illustrationTemplateItem({
    slug,
    title,
    image,
    cover: `refs/${slug}/${image}`,
    width,
    height,
    refs: [image],
  });
}

function illustrationTemplateItem(
  style: IllustrationStyle,
): IllustrationTemplateItem {
  return {
    slug: style.slug,
    title: style.title,
    illustrationStyleId: `image-style:${style.slug}`,
    previewImage: illustrationPreviewImage(style),
    cardPreviewImage: illustrationTemplateCardPreviewImage(style),
    previewImages: style.refs.map((ref) => {
      return illustrationAssetUrl(`refs/${style.slug}/${ref}`);
    }),
    width: style.width,
    height: style.height,
  };
}
