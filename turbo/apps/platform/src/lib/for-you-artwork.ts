import { platformStaticAssetUrl } from "./static-assets.ts";

// Okou-original 2.5:1 covers for the For you banner. Header ink follows the
// uncovered artwork, independently of the app theme. Its container breakpoints
// track where dark trees, roofs or water move behind the title as the crop changes.
// Query widths exclude the main container’s 4rem of desktop horizontal padding.
// Progress palettes retain separate compact and wide active/track colors.
export const forYouCovers = [
  {
    id: "cover-01",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-01-dae5e2af3215.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-01-thumb-beb59cdbe6bd.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["26 128 158", "228 242 247"],
      },
      compact: {
        bar: ["26 119 158", "226 242 248"],
      },
    },
  },
  {
    id: "cover-02",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-02-c4e423a845da.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-02-thumb-6e0c54da4455.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["106 99 78", "238 237 236"],
      },
      compact: {
        bar: ["26 117 158", "224 242 250"],
      },
    },
  },
  {
    id: "cover-03",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-03-7833024f9308.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-03-thumb-72da71763deb.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[40rem]/for-you:[--for-you-ink:255_255_255] @min-[96rem]/for-you:[--for-you-ink:36_36_36]",
      wide: {
        bar: ["185 244 241", "38 145 141"],
      },
      compact: {
        bar: ["158 120 26", "252 243 222"],
      },
    },
  },
  {
    id: "cover-04",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-04-8bd71d3d0364.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-04-thumb-eaf89a5a0480.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["41 100 142", "231 238 243"],
      },
      compact: {
        bar: ["26 94 158", "227 238 247"],
      },
    },
  },
  {
    id: "cover-05",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-05-c0518205f46a.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-05-thumb-87f12089b719.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:255_255_255] @min-[36rem]/for-you:[--for-you-ink:36_36_36]",
      wide: {
        bar: ["216 207 221", "92 91 93"],
      },
      compact: {
        bar: ["200 203 229", "79 82 104"],
      },
    },
  },
  {
    id: "cover-06",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-06-51bbed54ce35.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-06-thumb-95ca9506d7b5.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["60 134 49", "234 242 232"],
      },
      compact: {
        bar: ["26 134 158", "228 243 247"],
      },
    },
  },
  {
    id: "cover-07",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-07-e4c980c62f38.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-07-thumb-ad9879df695e.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[80rem]/for-you:[--for-you-ink:255_255_255] @min-[88rem]/for-you:[--for-you-ink:36_36_36]",
      wide: {
        bar: ["31 89 153", "230 237 244"],
      },
      compact: {
        bar: ["26 108 158", "228 239 247"],
      },
    },
  },
  {
    id: "cover-08",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-08-b848542ef383.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-08-thumb-e4b71d5847f1.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["158 122 26", "251 243 224"],
      },
      compact: {
        bar: ["70 113 83", "235 239 236"],
      },
    },
  },
  {
    id: "cover-09",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-09-b4d14a817e11.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-09-thumb-2c41b44bce1d.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:255_255_255]",
      wide: {
        bar: ["185 211 244", "48 87 135"],
      },
      compact: {
        bar: ["185 211 244", "43 86 140"],
      },
    },
  },
  {
    id: "cover-10",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-10-eb2c8032f5bc.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-10-thumb-b31ebc318796.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["45 138 100", "232 242 238"],
      },
      compact: {
        bar: ["38 146 125", "231 243 241"],
      },
    },
  },
  {
    id: "cover-11",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-11-9a0bb233c32b.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-11-thumb-32fd94948836.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["158 30 26", "246 229 228"],
      },
      compact: {
        bar: ["26 110 158", "227 240 248"],
      },
    },
  },
  {
    id: "cover-12",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-12-fa0354c4a6e0.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-12-thumb-2c69c0ec1771.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[76rem]/for-you:[--for-you-ink:255_255_255]",
      wide: {
        bar: ["26 120 158", "229 241 246"],
      },
      compact: {
        bar: ["26 116 158", "228 240 246"],
      },
    },
  },
  {
    id: "cover-13",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-13-6afd53add535.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-13-thumb-3a78b4a5581b.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[48rem]/for-you:[--for-you-ink:255_255_255] @min-[104rem]/for-you:[--for-you-ink:36_36_36]",
      wide: {
        bar: ["48 136 118", "232 242 240"],
      },
      compact: {
        bar: ["26 130 158", "228 243 247"],
      },
    },
  },
  {
    id: "cover-14",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-14-38ad560cb8ee.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-14-thumb-b2e919051b48.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[60rem]/for-you:[--for-you-ink:255_255_255]",
      wide: {
        bar: ["204 217 224", "86 93 98"],
      },
      compact: {
        bar: ["41 95 142", "231 237 243"],
      },
    },
  },
  {
    id: "cover-15",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-15-1fd78847e1e8.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-15-thumb-6a93a13eb6c8.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[104rem]/for-you:[--for-you-ink:255_255_255]",
      wide: {
        bar: ["158 123 26", "251 243 224"],
      },
      compact: {
        bar: ["158 122 26", "253 244 222"],
      },
    },
  },
  {
    id: "cover-16",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-16-db44fe9ad13b.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-16-thumb-8ff4893544d7.webp",
    ),
    header: {
      inkClassName:
        "[--for-you-ink:36_36_36] @min-[68rem]/for-you:[--for-you-ink:255_255_255] @min-[88rem]/for-you:[--for-you-ink:36_36_36]",
      wide: {
        bar: ["42 130 142", "231 242 243"],
      },
      compact: {
        bar: ["26 113 158", "226 241 248"],
      },
    },
  },
  {
    id: "cover-17",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-17-39b84fc3729c.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-17-thumb-2527d154ca8f.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["135 69 49", "242 235 232"],
      },
      compact: {
        bar: ["158 79 26", "252 234 222"],
      },
    },
  },
  {
    id: "cover-18",
    src: platformStaticAssetUrl(
      "views/for-you/assets/cover-18-a36171f0dc3f.webp",
    ),
    thumbnail: platformStaticAssetUrl(
      "views/for-you/assets/cover-18-thumb-d742db4b4a7f.webp",
    ),
    header: {
      inkClassName: "[--for-you-ink:36_36_36]",
      wide: {
        bar: ["26 109 158", "226 240 248"],
      },
      compact: {
        bar: ["26 100 158", "226 238 249"],
      },
    },
  },
] as const;

type ForYouCoverId = (typeof forYouCovers)[number]["id"];

// The first cover is the default.
export const DEFAULT_FOR_YOU_COVER_ID: ForYouCoverId = forYouCovers[0].id;

// Shown once the last card is handled: Okou takes a breather with the user.
export const forYouCompleteIllustration = platformStaticAssetUrl(
  "views/for-you/assets/take-a-breather-fc0fc8a8ff33.webp",
);

// The originals are tightly cropped. Sparse drawings use the full square, and
// densely drawn subjects have a little more inset to balance their visual weight.
function cardIllustration(
  filename: string,
  insetClassName: "p-0" | "p-[7%]" | "p-[14%]" = "p-[7%]",
) {
  return {
    src: platformStaticAssetUrl(`views/for-you/assets/${filename}`),
    insetClassName,
  };
}

export const forYouIllustrations = [
  cardIllustration("unlock-opportunities-5872dbf43f59.webp", "p-[14%]"),
  cardIllustration("set-the-pace-5fc2e4182e11.webp"),
  cardIllustration("nurture-growth-d3db0a894266.webp"),
  cardIllustration("build-bridges-8fe967b85524.webp"),
  cardIllustration("weigh-options-1689837de7b5.webp"),
  cardIllustration("safeguard-work-de4b41889059.webp", "p-0"),
  cardIllustration("set-priorities-d973ec9b2749.webp", "p-[14%]"),
  cardIllustration("create-ideas-05ae08e5ccc8.webp", "p-[14%]"),
  cardIllustration("launch-plans-e2c1963bbbd9.webp", "p-0"),
  cardIllustration("connect-the-dots-0c26a5aa7266.webp"),
  cardIllustration("move-work-forward-a96629f67aed.webp"),
  cardIllustration("bring-clarity-92972af14a40.webp"),
  cardIllustration("read-and-review-1265cd702475.webp", "p-[14%]"),
  cardIllustration("sort-the-inbox-fcaa91dcdd3b.webp"),
  cardIllustration("deliver-results-2c6b5d3b55ca.webp"),
  cardIllustration("find-the-way-1319abfe9fd6.webp"),
  cardIllustration("organize-threads-f64528a49aff.webp"),
  cardIllustration("take-a-breather-fc0fc8a8ff33.webp", "p-0"),
  cardIllustration("share-insights-f3ae2febde35.webp", "p-0"),
  cardIllustration("investigate-details-2340a6b01547.webp"),
] as const;
