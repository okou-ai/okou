import { command, computed, state } from "ccstate";
import type {
  BuiltinDocumentTemplateItem,
  BuiltinIllustrationTemplateItem,
  BuiltinPresentationTemplateItem,
  BuiltinTemplatesResponse,
  BuiltinWebsiteTemplateItem,
  BuiltinWorkflowTemplateItem,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { i18n } from "../../i18n/index.ts";
import { DEFAULT_LOCALE, type SupportedLocale } from "../../i18n/resources.ts";
import { locale$ } from "../locale.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { builtinTemplatesContract } from "@okouai/api-contracts/client/builtin-templates";

type Localized<T> = T & { readonly englishTitle: string };

/**
 * Read-only projection of `GET /api/builtin-templates`. Loaded lazily when a
 * surface needs built-in templates (capability shelves, template previews, or
 * `/prompt?template=...`) so the initial bundle does not ship catalog data.
 */
export interface BuiltinTemplateCatalog {
  readonly presentations: readonly Localized<BuiltinPresentationTemplateItem>[];
  readonly documents: readonly Localized<BuiltinDocumentTemplateItem>[];
  readonly illustrations: readonly Localized<BuiltinIllustrationTemplateItem>[];
  readonly posters: readonly Localized<BuiltinIllustrationTemplateItem>[];
  readonly technicalImages: readonly Localized<BuiltinIllustrationTemplateItem>[];
  readonly productMaterialImages: readonly Localized<BuiltinIllustrationTemplateItem>[];
  readonly websites: readonly Localized<BuiltinWebsiteTemplateItem>[];
  readonly workflows: readonly BuiltinWorkflowTemplateItem[];
  findPresentationByTemplateId(
    templateId: string,
  ): BuiltinPresentationTemplateItem | undefined;
  findDocument(idOrSlug: string): BuiltinDocumentTemplateItem | undefined;
  findWebsite(idOrSlug: string): BuiltinWebsiteTemplateItem | undefined;
}

function templateCopy(locale: SupportedLocale) {
  const options = { lng: locale, returnObjects: true } as const;
  const titles = i18n.t(($) => {
    return $.chat.templates.builtinTitles;
  }, options);
  const descriptions = i18n.t(($) => {
    return $.documentTemplates.descriptions;
  }, options);
  const examples = i18n.t(($) => {
    return $.chat.websiteExamples.items;
  }, options);
  return {
    titles: new Map(Object.entries(titles)),
    descriptions: new Map(Object.entries(descriptions)),
    examples: new Map(Object.entries(examples)),
  };
}

function createBuiltinTemplateCatalog(
  response: BuiltinTemplatesResponse,
  locale: SupportedLocale,
): BuiltinTemplateCatalog {
  const copy = locale === DEFAULT_LOCALE ? undefined : templateCopy(locale);

  // The API can publish a template before a running client has its copy.
  function localize<T extends { slug: string; title: string }>(item: T) {
    return {
      ...item,
      englishTitle: item.title,
      title: copy?.titles.get(item.slug) ?? item.title,
    };
  }

  // Keep the short scene name in both display and English search.
  const presentations = response.presentations.map((item) => {
    return localize(
      item.slug.startsWith("ambient-")
        ? { ...item, title: item.title.replace(/^Ambient /u, "") }
        : item,
    );
  });
  const documents = response.documents.map((item) => {
    return {
      ...localize(item),
      description: copy?.descriptions.get(item.slug) ?? item.description,
    };
  });
  const websites = response.websites.map((item) => {
    return {
      ...item,
      englishTitle: item.title,
      title: copy?.examples.get(item.slug)?.title ?? item.title,
    };
  });
  const presentationByTemplateId = new Map(
    presentations.map((item) => {
      return [item.templateId, item] as const;
    }),
  );
  const documentById = new Map<string, BuiltinDocumentTemplateItem>();
  for (const item of documents) {
    documentById.set(item.id, item);
    documentById.set(item.slug, item);
  }
  const websiteById = new Map<string, BuiltinWebsiteTemplateItem>();
  for (const item of websites) {
    websiteById.set(item.id, item);
    websiteById.set(item.slug, item);
    websiteById.set(item.templateId, item);
  }

  return {
    presentations,
    documents,
    illustrations: response.illustrations.map(localize),
    posters: response.posters.map(localize),
    technicalImages: response.technicalImages.map(localize),
    productMaterialImages: response.productMaterialImages.map(localize),
    websites,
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

const revision$ = state(0);
export const refreshBuiltinTemplateCatalog$ = command(({ set }) => {
  set(revision$, (revision) => {
    return revision + 1;
  });
});

const builtinTemplatesResponse$ = computed(async (get) => {
  get(revision$);
  const result = await accept(
    get(apiClient$)(builtinTemplatesContract).get(),
    [200],
  );
  return result.body;
});

// Changing the UI language reuses the same on-demand catalog request.
export const builtinTemplateCatalog$ = computed(async (get) => {
  const locale = get(locale$);
  const response = await get(builtinTemplatesResponse$);
  return createBuiltinTemplateCatalog(response, locale);
});
