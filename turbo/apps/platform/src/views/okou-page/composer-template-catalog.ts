// Catalog selections shared by the composer's recommendations and detail previews.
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
  item: BuiltinIllustrationTemplateItem,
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

export interface ComposerTemplatePreview {
  readonly slug: string;
  readonly title: string;
  readonly coverUrl: string;
  readonly template: GenerationTemplateRequest;
  readonly attachment: ComposerTemplateAttachment;
  readonly websiteItem?: BuiltinWebsiteTemplateItem;
}

export function illustrationPreview(
  item: BuiltinIllustrationTemplateItem,
): ComposerTemplatePreview {
  // Width-only preserves portrait artwork before the recommendation tile crops it.
  const cover = r2ImageTransformUrl(item.cardPreviewImage, { width: 416 });
  return {
    slug: item.slug,
    title: item.title,
    coverUrl: cover,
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
