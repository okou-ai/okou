import {
  array,
  number,
  object,
  record,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const BUILTIN_DOCUMENT_TEMPLATE_CATEGORIES = [
  "creative-brief",
  "contract",
  "service-agreement",
  "invoice",
  "report",
  "guide",
  "letter",
  "business-record",
] as const;

export const builtinDocumentTemplateCategorySchema = zEnum(
  BUILTIN_DOCUMENT_TEMPLATE_CATEGORIES,
);

export type BuiltinDocumentTemplateCategory = zInfer<
  typeof builtinDocumentTemplateCategorySchema
>;

export const builtinPresentationTemplateItemSchema = object({
  slug: string().min(1),
  title: string().min(1),
  embedUrl: string().min(1),
  previewImage: string().min(1),
  previewImages: array(string().min(1)),
  slideCount: number().int().positive(),
  cardPreviewImage: string().min(1),
  cardPreviewImagesByTheme: record(string(), string()),
  colorSystemId: string().min(1),
  templateId: string().min(1),
});

export const builtinDocumentTemplateItemSchema = object({
  id: string().min(1),
  slug: string().min(1),
  title: string().min(1),
  description: string().min(1),
  category: builtinDocumentTemplateCategorySchema,
  previewImageUrl: string().min(1),
  previewPages: array(string().min(1)),
});

export const builtinIllustrationTemplateItemSchema = object({
  slug: string().min(1),
  title: string().min(1),
  illustrationStyleId: string().min(1),
  previewImage: string().min(1),
  previewImages: array(string().min(1)),
  cardPreviewImage: string().min(1),
  width: number().int().positive(),
  height: number().int().positive(),
});

export const builtinWebsiteTemplateItemSchema = object({
  id: string().min(1),
  slug: string().min(1),
  title: string().min(1),
  description: string().min(1),
  templateId: string().min(1),
  previewUrl: string().min(1),
  previewVideoUrl: string().min(1).optional(),
  previewImageUrl: string().min(1),
});

export const builtinWorkflowTemplateItemSchema = object({
  id: string().min(1),
  title: string().min(1),
  description: string().min(1),
  shortDescription: string().min(1),
  category: string().min(1),
  connectorSlugs: array(string().min(1)),
});

export const builtinTemplatesResponseSchema = object({
  presentations: array(builtinPresentationTemplateItemSchema),
  documents: array(builtinDocumentTemplateItemSchema),
  illustrations: array(builtinIllustrationTemplateItemSchema),
  socialImages: array(builtinIllustrationTemplateItemSchema).optional(),
  posters: array(builtinIllustrationTemplateItemSchema),
  technicalImages: array(builtinIllustrationTemplateItemSchema),
  // Additive rollout field; require after pre-change APIs and 300s caches drain.
  productMaterialImages: array(
    builtinIllustrationTemplateItemSchema,
  ).optional(),
  websites: array(builtinWebsiteTemplateItemSchema),
  workflows: array(builtinWorkflowTemplateItemSchema),
});

export type BuiltinPresentationTemplateItem = zInfer<
  typeof builtinPresentationTemplateItemSchema
>;
export type BuiltinDocumentTemplateItem = zInfer<
  typeof builtinDocumentTemplateItemSchema
>;
export type BuiltinIllustrationTemplateItem = zInfer<
  typeof builtinIllustrationTemplateItemSchema
>;
export type BuiltinWebsiteTemplateItem = zInfer<
  typeof builtinWebsiteTemplateItemSchema
>;
export type BuiltinWorkflowTemplateItem = zInfer<
  typeof builtinWorkflowTemplateItemSchema
>;
export type BuiltinTemplatesResponse = zInfer<
  typeof builtinTemplatesResponseSchema
>;

export const builtinTemplatesContract = c.router({
  get: {
    method: "GET",
    path: "/api/builtin-templates",
    headers: authHeadersSchema,
    responses: {
      200: builtinTemplatesResponseSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Read the curated built-in generation template catalogs",
  },
});

export type BuiltinTemplatesContract = typeof builtinTemplatesContract;
