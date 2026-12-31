import {
  POSTER_TEMPLATE_ITEMS,
  TECHNICAL_IMAGE_TEMPLATE_ITEMS,
} from "@okouai/core/illustration-template-items";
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
  technicalStyles,
  useImage,
} from "./composer-image-categories-test-helpers.ts";

const context = testContext();
const { setupImagePage } = createImageCategoryHelpers(context);

test.each([
  { category: "Poster", title: "Ukiyo-e", slug: "ukiyo-e-poster" },
  { category: "Poster", title: "Surrealism", slug: "surrealism-poster" },
  { category: "Poster", title: "Dark Gothic", slug: "dark-gothic-poster" },
  { category: "Poster", title: "Kinetic Type", slug: "kinetic-type-poster" },
  { category: "Poster", title: "Cyanotype", slug: "cyanotype-poster" },
  { category: "Poster", title: "Screen Print", slug: "screen-print" },
  ...technicalStyles.map((style) => {
    return { category: "3D & Technical", ...style };
  }),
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
    const catalogItem = [
      ...POSTER_TEMPLATE_ITEMS,
      ...TECHNICAL_IMAGE_TEMPLATE_ITEMS,
    ].find((item) => {
      return item.slug === slug;
    })!;
    expect(card.querySelector("img")?.src).toBe(
      r2ImageTransformUrl(
        catalogItem.previewImage,
        category === "Poster"
          ? { width: 600, height: 800, fit: "cover" }
          : { width: 640, height: 480, fit: "cover" },
      ),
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
