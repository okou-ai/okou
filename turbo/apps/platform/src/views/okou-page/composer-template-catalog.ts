// Catalog selections shared by the composer's recommendations and detail previews.
import {
  presentationTemplateEmbedUrl,
  type PresentationTemplateEmbedSlug,
} from "@okouai/core/official-template-preview-urls";
import type {
  BuiltinDocumentTemplateItem,
  BuiltinIllustrationTemplateItem,
  BuiltinPresentationTemplateItem,
  BuiltinWebsiteTemplateItem,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type { BuiltinTemplateCatalog } from "../../signals/external/builtin-template-catalog.ts";
import type { ComposerTemplateAttachment } from "../../signals/okou-page/tiptap-workflow-composer.ts";

// The preview control sits over the upper right of the default cover.
// Use the artwork's tone even in dark mode, without reading image pixels.
export const lightPresentationCovers: ReadonlySet<string> = new Set([
  "ambient-air",
  "ambient-canopy",
  "ambient-prism",
  "cmf-fluted-glass",
  "cmf-celadon-glaze",
  "cmf-anodized-aluminium",
  "data-report-presentation",
  "editorial-magazine-deck",
  "pixel-glitch",
  "neo-brutalism",
  "blueprint-academy",
  "bloom-pitch",
  "mosaic-geometric-pitch",
  "lumina-creative-studio",
  "crayon-learning-deck",
  "business-data-presentation",
  "playful-launch-presentation",
  "precision-minimal",
] satisfies PresentationTemplateEmbedSlug[]);

const ambientStories = [
  ["ambient-tide", "The Internet Beneath the Sea"],
  ["ambient-soundings", "One Mountain, Two Climates"],
  ["ambient-air", "The Three-Point Revolution"],
  ["ambient-voile", "The Shape of Silence"],
  ["ambient-canopy", "A City in the Shade"],
  ["ambient-borealis", "When the Sky Turns Green"],
  ["ambient-prism", "Why Neon Won’t Print"],
  ["ambient-groove", "The Night Train"],
  ["cmf-fluted-glass", "Light & Structure"],
  ["cmf-cnc-chamfer", "Machined Silence"],
  ["cmf-celadon-glaze", "Quiet Hospitality"],
  ["cmf-liquid-metal", "Fluid Interfaces"],
  ["cmf-anodized-aluminium", "Tactile Instruments"],
  ["cmf-smoked-titanium", "Caliber Zero"],
  ["cmf-brushed-steel", "Autonomous Mobility"],
] as const satisfies readonly (readonly [
  PresentationTemplateEmbedSlug,
  string,
])[];

// The live player may run only the bundled list of reviewed publications.
// A stale catalog (or an unrelated URL) keeps the script-free document viewer.
export function ambientShowcase(item: BuiltinPresentationTemplateItem) {
  const story = ambientStories.find(([slug]) => {
    return (
      slug === item.slug && presentationTemplateEmbedUrl(slug) === item.embedUrl
    );
  });
  if (!story) {
    return undefined;
  }
  const [slug, title] = story;
  const url = presentationTemplateEmbedUrl(slug);
  // Scripted previews must stay cross-origin from the application.
  if (new URL(url).origin === window.location.origin) {
    return undefined;
  }
  const base = url.replace(/\.html$/u, "");
  return { title, url: `${base}-preview.html`, clip: `${base}-hover-v2.mp4` };
}

export function hasPresentationTemplateThemes(
  item: BuiltinPresentationTemplateItem,
): boolean {
  return Object.keys(item.cardPreviewImagesByTheme).length > 0;
}

export function defaultPresentationTemplateThemeId(
  item: BuiltinPresentationTemplateItem,
): string {
  return item.colorSystemId.replace("color-system:", "");
}

export function presentationTemplateColorSystemId(themeId: string): string {
  return `color-system:${themeId}`;
}

export function toPresentationGenerationTemplate(
  item: BuiltinPresentationTemplateItem,
  colorSystemId = hasPresentationTemplateThemes(item)
    ? presentationTemplateColorSystemId(
        defaultPresentationTemplateThemeId(item),
      )
    : undefined,
): GenerationTemplateRequest {
  return {
    type: "presentation",
    selection: {
      templateId: item.templateId,
      ...(colorSystemId ? { colorSystemId } : {}),
      previewUrl: item.embedUrl,
    },
  };
}

function toIllustrationGenerationTemplate(
  item: Pick<BuiltinIllustrationTemplateItem, "illustrationStyleId">,
): GenerationTemplateRequest {
  return {
    type: "illustration",
    selection: {
      illustrationStyleId: item.illustrationStyleId,
    },
  };
}

function toWebsiteGenerationTemplate(
  item: BuiltinWebsiteTemplateItem,
): GenerationTemplateRequest {
  return {
    type: "website",
    selection: { websiteTemplateId: item.id },
  };
}

export function toDocumentGenerationTemplate(
  item: BuiltinDocumentTemplateItem,
): GenerationTemplateRequest {
  return {
    type: "document",
    selection: { documentTemplateId: item.id },
  };
}

export type ComposerTemplatePreviewCategory = "illustration" | "website";

export type ComposerTemplatePreview = {
  readonly pages?: readonly string[];
  readonly slug: string;
  readonly title: string;
  readonly coverUrl: string;
  readonly template: GenerationTemplateRequest;
  readonly attachment: ComposerTemplateAttachment;
} & (
  | { readonly imageUrl: string; readonly websiteItem?: never }
  | { readonly websiteItem: BuiltinWebsiteTemplateItem }
);

export function illustrationPreview(
  item: Pick<
    BuiltinIllustrationTemplateItem,
    "slug" | "title" | "illustrationStyleId" | "cardPreviewImage"
  >,
): ComposerTemplatePreview {
  // Width-only preserves portrait artwork before the recommendation tile crops it.
  const cover = r2ImageTransformUrl(item.cardPreviewImage, { width: 416 });
  return {
    slug: item.slug,
    title: item.title,
    coverUrl: cover,
    imageUrl: item.cardPreviewImage,
    template: toIllustrationGenerationTemplate(item),
    attachment: {
      type: "illustration",
      title: item.title,
      category: "illustration",
      previewImageUrl: cover,
    },
  };
}

export function websitePreview(
  item: BuiltinWebsiteTemplateItem,
): ComposerTemplatePreview {
  return {
    slug: item.slug,
    title: item.title,
    coverUrl: r2ImageTransformUrl(item.previewImageUrl, {
      width: 416,
      height: 234,
    }),
    template: toWebsiteGenerationTemplate(item),
    attachment: {
      type: "website",
      title: item.title,
      category: "website",
    },
    websiteItem: item,
  };
}

/** The complete recommendation shelf, in curated catalog order. */
export function composerTemplatePreviews(
  category: ComposerTemplatePreviewCategory,
  catalog: BuiltinTemplateCatalog | null,
): readonly ComposerTemplatePreview[] {
  if (catalog === null) {
    return [];
  }
  return category === "illustration"
    ? catalog.illustrations.map(illustrationPreview)
    : catalog.websites.map(websitePreview);
}
