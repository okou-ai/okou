const baseUrl =
  "https://static.vm0.io/vm0/artifact-templates/illustration/brand-guides-v1";

const designs = [
  {
    slug: "sovra",
    direction:
      "Record label with silver foil, vinyl grooves, a deep red sleeve and cassette packaging",
    palette: "#190E12 #F3EEE9 #D53926",
  },
  {
    slug: "velin",
    direction:
      "Fragrance studio with warm translucent glass, fine linen and ivory labels",
    palette: "#4C2D1C #FCF1DB #C9905D",
  },
  {
    slug: "pomp",
    direction:
      "Children's paper goods with hard cut-paper shadows, primary shapes and tactile stationery",
    palette: "#14268D #E8D4FF #F33224",
  },
  {
    slug: "coda",
    direction:
      "Experimental theater with black space, expressive hands and high-contrast performance posters",
    palette: "#120F11 #F8F4EF #C32C30",
  },
  {
    slug: "folio",
    direction:
      "AI writing software with a folded paper bird, open skies and an editorial document editor",
    palette: "#182B41 #F9F7EF #91AAC7",
  },
  {
    slug: "parall",
    direction:
      "Optical instruments with sharp prismatic refraction, acid yellow strips and plum lettering",
    palette: "#251834 #F1E7F7 #E5F761",
  },
  {
    slug: "alder-fell",
    direction:
      "Mountain lodge with engraved natural history illustrations, warm paper and trail signs",
    palette: "#192C28 #F4EAD6 #C59760",
  },
  {
    slug: "kumo",
    direction:
      "Neighborhood grocer with rounded type, persimmon orange, ice blue and canvas totes",
    palette: "#442016 #FFEDCD #EF621E",
  },
  {
    slug: "revia",
    direction:
      "Contemporary dance with blurred red fabric, lime motion graphics and performance posters",
    palette: "#3C080F #FBE1D8 #E1FF53",
  },
  {
    slug: "selo",
    direction:
      "Textiles with geometric woven patterns, cream tags and dark warp threads",
    palette: "#201F19 #EDE3CB #B84524",
  },
  {
    slug: "tally",
    direction:
      "Personal finance software with dark green dashboards, mint data traces and portfolio charts",
    palette: "#04261E #E3F6E9 #73ECAA",
  },
  {
    slug: "bytebloom",
    direction:
      "Digital florist with lilac flowers, pixel grids and neon green accents",
    palette: "#180E28 #DAC5FE #CDFF4F",
  },
  {
    slug: "pace",
    direction:
      "Running software with high-contrast sports photography, orange type and a watch interface",
    palette: "#151410 #FFF9EF #FA430D",
  },
  {
    slug: "limone",
    direction:
      "Coastal dining with cobalt hand lettering, citrus yellow and postcard menus",
    palette: "#133F73 #FFF8D9 #FFCC31",
  },
  {
    slug: "axiom",
    direction:
      "Architecture practice with sectional grids, concrete stairs and restrained signage",
    palette: "#292520 #F6F1E5 #B94F26",
  },
  {
    slug: "fallow",
    direction:
      "Natural wine store with burgundy screen printing, fruit stains and bottle labels",
    palette: "#3B121E #FBE0DE #933D4C",
  },
  {
    slug: "noctelle",
    direction:
      "Opera house with teal velvet, gold details and symmetrical programs",
    palette: "#081D21 #FCEBD2 #CFB480",
  },
  {
    slug: "onda",
    direction:
      "Art glass with amber highlights, dark water and luminous circular reflections",
    palette: "#052E33 #F9EDCD #F9A33C",
  },
  {
    slug: "kiln",
    direction:
      "Ceramic incense ware with green glazes, debossed marks and fired clay",
    palette: "#123329 #E1E9D9 #849A77",
  },
  {
    slug: "phase",
    direction:
      "Audio editing software with a silver waveform sculpture, yellow transport controls and a dark timeline",
    palette: "#101012 #F1F0E9 #F5E64B",
  },
  {
    slug: "deka",
    direction:
      "Industrial design with silver modular components and yellow construction bands",
    palette: "#201F1D #F3F0E8 #FFCC0E",
  },
  {
    slug: "orika",
    direction:
      "Floral design with folded paper petals, rose stock and a deep red seal",
    palette: "#681E22 #FFF0E9 #F28570",
  },
  {
    slug: "cairn",
    direction:
      "Independent publishing with navy clothbound books, cotton paper and stitched bindings",
    palette: "#172534 #F3EFE5 #8CAABC",
  },
  {
    slug: "iriel",
    direction:
      "Jewelry with polished silver, sculptural cuffs and layered reflections",
    palette: "#40080D #FFF4EA #BFC0C6",
  },
  {
    slug: "mingle",
    direction:
      "Collaborative whiteboard software with blue shapes, violet surfaces and shared sticky notes",
    palette: "#1327AA #DCD4FA #FF5034",
  },
  {
    slug: "relai",
    direction:
      "Cycling with long exposure light trails, racing red and slanted graphics",
    palette: "#101F32 #EAF3FB #F33423",
  },
  {
    slug: "puffin",
    direction:
      "Home furnishings with inflatable shapes, soft pink and saturated blue seams",
    palette: "#48134B #FFDFED #F34893",
  },
  {
    slug: "twice",
    direction:
      "Exhibition design with monochrome mazes, red portals and spatial wayfinding",
    palette: "#141311 #F5F2E8 #CC3726",
  },
] as const;

export const BRAND_GUIDES = designs.map(({ slug, direction, palette }) => {
  const base = `${baseUrl}/${slug}`;
  return {
    slug,
    direction,
    palette,
    id: `brand-guide:${slug}`,
    cover: `${base}/cover.webp`,
    pages: Array.from({ length: 6 }, (_, i) => {
      return `${base}/${i + 1}.webp`;
    }),
  };
});

export function findBrandGuide(id: string) {
  return BRAND_GUIDES.find((guide) => {
    return guide.id === id;
  });
}
