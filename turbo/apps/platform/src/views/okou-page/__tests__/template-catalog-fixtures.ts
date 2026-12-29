import {
  builtinTemplatesContract,
  type BuiltinTemplatesResponse,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

const catalog = buildBuiltinTemplatesResponse();

// Keep every style in the selected category. Ordering tests use the full catalog.
function smallCatalog(imageCategory?: string): BuiltinTemplatesResponse {
  return {
    presentations: catalog.presentations.filter((item) => {
      return (
        item.slug === "data-report-presentation" ||
        item.slug === "editorial-magazine-deck"
      );
    }),
    documents: catalog.documents.filter((item, index) => {
      return (
        index === 0 ||
        item.id === "document-template:itemized-invoice" ||
        item.id === "document-template:sidebar-report"
      );
    }),
    illustrations: catalog.illustrations.slice(0, 1),
    websites: catalog.websites.filter((item) => {
      return item.slug === "beauty-mistgallery";
    }),
    posters: imageCategory === "Poster" ? catalog.posters : [],
    technicalImages:
      imageCategory === "3D & Technical" ? catalog.technicalImages : [],
    productMaterialImages:
      imageCategory === "Product & Material"
        ? catalog.productMaterialImages
        : [],
    workflows: [],
  };
}

export function mockSmallTemplateCatalog(
  context: TestContext,
  imageCategory?: string,
) {
  const templates = smallCatalog(imageCategory);
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, templates);
  });
}
