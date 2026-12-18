import {
  SOCIAL_DESIGNS,
  SOCIAL_FORMATS,
  socialImageSelection,
} from "./social-image-templates";
import type { BuiltinTemplatesResponse } from "@okouai/api-contracts/contracts/builtin-templates";
import { DOCUMENT_TEMPLATE_ITEMS } from "./document-template-items";
import {
  ILLUSTRATION_TEMPLATE_ITEMS,
  POSTER_TEMPLATE_ITEMS,
  PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
  TECHNICAL_IMAGE_TEMPLATE_ITEMS,
  type IllustrationTemplateItem,
} from "./illustration-template-items";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "./presentation-template-items";
import { WEBSITE_TEMPLATE_ITEMS } from "./website-template-items";
import { WORKFLOW_TEMPLATE_ITEMS } from "./workflow-template-items";

/**
 * Projects the curated built-in template catalogs into the client-facing API
 * payload, omitting server-only fields such as document GitHub source refs and
 * workflow prompt guidance.
 */
export function buildBuiltinTemplatesResponse(): BuiltinTemplatesResponse {
  return {
    presentations: PRESENTATION_TEMPLATE_PICKER_ITEMS.map((item) => {
      return {
        slug: item.slug,
        title: item.title,
        embedUrl: item.embedUrl,
        previewImage: item.previewImage,
        previewImages: [...item.previewImages],
        slideCount: item.slideCount,
        cardPreviewImage: item.cardPreviewImage,
        cardPreviewImagesByTheme: { ...item.cardPreviewImagesByTheme },
        colorSystemId: item.colorSystemId,
        templateId: item.templateId,
      };
    }),
    documents: DOCUMENT_TEMPLATE_ITEMS.map((item) => {
      return {
        id: item.id,
        slug: item.slug,
        title: item.title,
        description: item.description,
        category: item.category,
        previewImageUrl: item.previewImageUrl,
        previewPages: [...item.previewPages],
      };
    }),
    illustrations: ILLUSTRATION_TEMPLATE_ITEMS.map(imageTemplate),
    socialImages: SOCIAL_DESIGNS.map((design) => {
      const { id, url, format } = socialImageSelection(
        design,
        SOCIAL_FORMATS[0],
      );
      return {
        ...design,
        illustrationStyleId: id,
        previewImage: url,
        previewImages: [url],
        cardPreviewImage: url,
        width: format.width,
        height: format.height,
      };
    }),
    posters: POSTER_TEMPLATE_ITEMS.map(imageTemplate),
    technicalImages: TECHNICAL_IMAGE_TEMPLATE_ITEMS.map(imageTemplate),
    productMaterialImages:
      PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS.map(imageTemplate),
    websites: WEBSITE_TEMPLATE_ITEMS.map((item) => {
      return {
        id: item.id,
        slug: item.slug,
        title: item.title,
        description: item.description,
        templateId: item.templateId,
        previewUrl: item.previewUrl,
        ...(item.previewVideoUrl && { previewVideoUrl: item.previewVideoUrl }),
        previewImageUrl: item.previewImageUrl,
      };
    }),
    workflows: WORKFLOW_TEMPLATE_ITEMS.map((item) => {
      return {
        id: item.id,
        title: item.title,
        description: item.description,
        shortDescription: item.shortDescription,
        category: item.category,
        connectorSlugs: [...item.connectorSlugs],
      };
    }),
  };
}

function imageTemplate(item: IllustrationTemplateItem) {
  return {
    slug: item.slug,
    title: item.title,
    illustrationStyleId: item.illustrationStyleId,
    previewImage: item.previewImage,
    previewImages: [...item.previewImages],
    cardPreviewImage: item.cardPreviewImage,
    width: item.width,
    height: item.height,
  };
}
