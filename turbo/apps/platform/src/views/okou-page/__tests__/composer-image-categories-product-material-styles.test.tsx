import { PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS } from "@okouai/core/illustration-template-items";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { mockSmallTemplateCatalog } from "./template-catalog-fixtures.ts";
import { expectInlineTemplate } from "./chat-composer-template-gallery-test-helpers.ts";
import {
  createImageCategoryHelpers,
  useImage,
} from "./composer-image-categories-test-helpers.ts";

const context = testContext();
const { setupImagePage } = createImageCategoryHelpers(context);

test.each([
  {
    category: "Product & Material",
    title: "Precision Minimalism",
    slug: "precision-minimalism",
  },
  {
    category: "Product & Material",
    title: "Functional Design",
    slug: "functional-design",
  },
  {
    category: "Product & Material",
    title: "Glassmorphism",
    slug: "glassmorphism",
  },
  {
    category: "Product & Material",
    title: "Cyber Minimalism",
    slug: "cyber-minimalism",
  },
  {
    category: "Product & Material",
    title: "Liquid Metal",
    slug: "liquid-metal",
  },
  {
    category: "Product & Material",
    title: "Anodized Aluminium",
    slug: "anodized-aluminium",
  },
  {
    category: "Product & Material",
    title: "Brushed Metal",
    slug: "brushed-metal",
  },
  {
    category: "Product & Material",
    title: "Glazed Ceramic",
    slug: "glazed-ceramic",
  },
  {
    category: "Product & Material",
    title: "Translucent Resin",
    slug: "translucent-resin",
  },
  {
    category: "Product & Material",
    title: "Fluted Glass",
    slug: "fluted-glass",
  },
  {
    category: "Product & Material",
    title: "Soft Textile",
    slug: "soft-textile",
  },
  {
    category: "Product & Material",
    title: "Carbon Fiber",
    slug: "carbon-fiber",
  },
  {
    category: "Product & Material",
    title: "Natural Wood",
    slug: "natural-wood",
  },
  {
    category: "Product & Material",
    title: "Grained Leather",
    slug: "grained-leather",
  },
  {
    category: "Product & Material",
    title: "Frosted Glass",
    slug: "frosted-glass",
  },
  {
    category: "Product & Material",
    title: "Silk Satin",
    slug: "silk-satin",
  },
  {
    category: "Product & Material",
    title: "Pearlescent Finish",
    slug: "pearlescent-finish",
  },
  {
    category: "Product & Material",
    title: "Embossed Paper",
    slug: "embossed-paper",
  },
])(
  "$category sends $title with the original brief",
  async ({ category, title, slug }) => {
    mockSmallTemplateCatalog(context, category);
    const chat = await setupImagePage();
    const editor = await findComposerEditor();
    const brief = "Illustrate a passenger ferry.";
    await fill(editor, brief);
    click(await findAction("button", "Image"));
    const picker = await screen.findByRole("group", { name: "Image styles" });
    click(await findAction("tab", category, picker));
    const styles = within(
      await within(picker).findByRole("tabpanel", { name: category }),
    );
    const card = styles.getByLabelText(title);
    const catalogItem = PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS.find((item) => {
      return item.slug === slug;
    })!;
    expect(card.querySelector("img")?.src).toBe(
      r2ImageTransformUrl(catalogItem.previewImage, {
        width: 600,
        height: 750,
        fit: "cover",
      }),
    );
    await useImage(card);
    await expectInlineTemplate(title);
    expect(editor).toHaveTextContent(brief);
    click(await findAction("button", "Send"));
    await waitFor(() => {
      expect(chat.runPrompts[0]).toContain(brief);
      expect(chat.selectedTemplates).toStrictEqual([
        {
          type: "illustration",
          selection: { illustrationStyleId: `image-style:${slug}` },
        },
      ]);
    });
  },
);
