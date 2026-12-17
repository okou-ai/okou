import { screen, waitFor, within } from "@testing-library/react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  createTemplateGalleryHelpers,
  expectInlineTemplate,
  openCreateTab,
} from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function setupImagePage(image = true) {
  const chat = mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerImageCategories]: image,
    },
  });
  return chat;
}

test("Image offers plain styles when image categories are off", async () => {
  await setupImagePage(false);
  const picker = within(await openCreateTab("Image"));
  const style = await picker.findByLabelText("Use template Emboss & Deboss");
  expect(picker.queryByLabelText("Filter by category")).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Bauhaus"),
  ).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Flow Visualization"),
  ).not.toBeInTheDocument();
  click(style);
  await expectInlineTemplate("Emboss & Deboss");
});

test("Image filters the posters and sends the selected style with the original brief", async () => {
  const chat = await setupImagePage();
  const editor = await findComposerEditor();
  await fill(editor, "Announce the summer regatta.");
  const panel = await openCreateTab("Image");
  const picker = within(panel);
  const tabs = await picker.findByRole("tablist", {
    name: "Filter by category",
  });
  expect(getAction("tab", "All", tabs)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  await picker.findByLabelText("Use template Bauhaus");
  expect(
    picker.getByLabelText("Use template Flow Visualization"),
  ).toBeInTheDocument();
  expect(
    picker.getByLabelText("Use template Emboss & Deboss"),
  ).toBeInTheDocument();
  expect(within(tabs).queryByText("Custom")).not.toBeInTheDocument();

  click(getAction("tab", "Illustration", tabs));
  const illustrations = within(
    await picker.findByRole("tabpanel", { name: "Illustration" }),
  );
  expect(
    illustrations.getByLabelText("Use template Emboss & Deboss"),
  ).toBeInTheDocument();
  expect(
    illustrations.queryByLabelText("Use template Bauhaus"),
  ).not.toBeInTheDocument();
  expect(
    illustrations.queryByLabelText("Use template Flow Visualization"),
  ).not.toBeInTheDocument();

  click(getAction("tab", "Poster", tabs));
  const posters = within(
    await picker.findByRole("tabpanel", { name: "Poster" }),
  );
  expect(
    posters.getAllByLabelText(/^Use template /u).map((card) => {
      return card.textContent;
    }),
  ).toStrictEqual([
    "Swiss Modernism",
    "Bauhaus",
    "Brutalism",
    "Risograph",
    "Art Deco",
    "Mid-Century Modern",
    "Punk Collage",
    "Pop Art",
    "Japanese Minimalism",
    "Ukiyo-e",
    "Surrealism",
    "Dark Gothic",
    "Kinetic Type",
    "Cyanotype",
  ]);
  const bauhaus = posters.getByLabelText("Use template Bauhaus");
  expect(bauhaus.querySelector("img")?.src).toContain(
    "template-card-illustration-bauhaus-poster-512.jpg",
  );
  click(bauhaus);
  await expectInlineTemplate("Bauhaus");
  expect(editor).toHaveTextContent("Announce the summer regatta.");
  click(await findAction("button", "Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      {
        type: "illustration",
        selection: { illustrationStyleId: "image-style:bauhaus-poster" },
      },
    ]);
  });
});

test.each([
  { category: "Poster", title: "Ukiyo-e", slug: "ukiyo-e-poster" },
  { category: "Poster", title: "Surrealism", slug: "surrealism-poster" },
  { category: "Poster", title: "Dark Gothic", slug: "dark-gothic-poster" },
  { category: "Poster", title: "Kinetic Type", slug: "kinetic-type-poster" },
  { category: "Poster", title: "Cyanotype", slug: "cyanotype-poster" },
  { category: "3D & Technical", title: "Exploded View", slug: "exploded-view" },
  {
    category: "3D & Technical",
    title: "Technical Blueprint",
    slug: "technical-blueprint",
  },
  { category: "3D & Technical", title: "Wireframe 3D", slug: "wireframe-3d" },
  { category: "3D & Technical", title: "Cutaway View", slug: "cutaway-view" },
  {
    category: "3D & Technical",
    title: "Flow Visualization",
    slug: "flow-visualization",
  },
])(
  "$category sends $title with the original brief",
  async ({ category, title, slug }) => {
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
    const card = styles.getByLabelText(`Use template ${title}`);
    expect(card.querySelector("img")?.src).toContain(
      `template-card-illustration-${slug}-512.jpg`,
    );
    click(card);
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
