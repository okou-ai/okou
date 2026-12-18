import {
  builtinTemplatesContract,
  type BuiltinTemplatesResponse,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

// Keep the named previews and ordering controls without rendering every card.
function smallCatalog(): BuiltinTemplatesResponse {
  const catalog = buildBuiltinTemplatesResponse();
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
    websites: catalog.websites.slice(0, 1),
    posters: [],
    technicalImages: [],
    productMaterialImages: [],
    workflows: [],
  };
}

const templates = smallCatalog();

export function mockSmallTemplateCatalog(context: TestContext) {
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, templates);
  });
}
