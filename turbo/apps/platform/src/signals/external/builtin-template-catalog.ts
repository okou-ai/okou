import { computed } from "ccstate";
import { builtinTemplatesContract } from "@okouai/api-contracts/client/builtin-templates";
import type {
  BuiltinDocumentTemplateItem,
  BuiltinIllustrationTemplateItem,
  BuiltinPresentationTemplateItem,
  BuiltinTemplatesResponse,
  BuiltinWebsiteTemplateItem,
  BuiltinWorkflowTemplateItem,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";

/**
 * Read-only projection of `GET /api/builtin-templates`. Loaded lazily when a
 * surface needs built-in templates (capability shelves, template previews, or
 * `/prompt?template=...`) so the initial bundle does not ship catalog data.
 */
export interface BuiltinTemplateCatalog {
  readonly presentations: readonly BuiltinPresentationTemplateItem[];
  readonly documents: readonly BuiltinDocumentTemplateItem[];
  readonly illustrations: readonly BuiltinIllustrationTemplateItem[];
  readonly socialImages: readonly BuiltinIllustrationTemplateItem[];
  readonly posters: readonly BuiltinIllustrationTemplateItem[];
  readonly technicalImages: readonly BuiltinIllustrationTemplateItem[];
  readonly productMaterialImages: readonly BuiltinIllustrationTemplateItem[];
  readonly websites: readonly BuiltinWebsiteTemplateItem[];
  readonly workflows: readonly BuiltinWorkflowTemplateItem[];
  findPresentationByTemplateId(
    templateId: string,
  ): BuiltinPresentationTemplateItem | undefined;
  findDocument(idOrSlug: string): BuiltinDocumentTemplateItem | undefined;
  findWebsite(idOrSlug: string): BuiltinWebsiteTemplateItem | undefined;
}

export function createBuiltinTemplateCatalog(
  response: BuiltinTemplatesResponse,
): BuiltinTemplateCatalog {
  // Keep the short scene name consistent in the gallery, preview and composer.
  const presentations = response.presentations.map((item) => {
    return item.slug.startsWith("ambient-")
      ? { ...item, title: item.title.replace(/^Ambient /u, "") }
      : item;
  });
  const presentationByTemplateId = new Map(
    presentations.map((item) => {
      return [item.templateId, item] as const;
    }),
  );
  const documentById = new Map<string, BuiltinDocumentTemplateItem>();
  for (const item of response.documents) {
    documentById.set(item.id, item);
    documentById.set(item.slug, item);
  }
  const websiteById = new Map<string, BuiltinWebsiteTemplateItem>();
  for (const item of response.websites) {
    websiteById.set(item.id, item);
    websiteById.set(item.slug, item);
    websiteById.set(item.templateId, item);
  }

  return {
    presentations,
    documents: response.documents,
    illustrations: response.illustrations,
    socialImages: response.socialImages ?? [],
    posters: response.posters,
    technicalImages: response.technicalImages,
    // Remove the default once pre-product-material catalogs have drained from the API, rollback targets and client caches.
    productMaterialImages: response.productMaterialImages ?? [],
    websites: response.websites,
    workflows: response.workflows,
    findPresentationByTemplateId(templateId) {
      return presentationByTemplateId.get(templateId);
    },
    findDocument(idOrSlug) {
      const normalized = idOrSlug.trim();
      return documentById.get(normalized);
    },
    findWebsite(idOrSlug) {
      const normalized = idOrSlug.trim();
      return (
        websiteById.get(normalized) ??
        websiteById.get(normalized.replace(/^website-template:/u, ""))
      );
    },
  };
}

/** Curated built-in template catalogs for the signed-in session. */
export const builtinTemplateCatalog$ = computed(
  async (get): Promise<BuiltinTemplateCatalog> => {
    get(authenticatedSessionKey$);
    const client = get(apiClient$)(builtinTemplatesContract, {
      apiBase: "api",
    });
    const result = await accept(client.get(), [200]);
    return createBuiltinTemplateCatalog(result.body);
  },
);
