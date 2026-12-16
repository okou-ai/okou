import { screen, waitFor, within } from "@testing-library/react";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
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
  openTemplateRecommendations,
} from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function setupImagePage(tray = true, image = true) {
  const chat = mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ComposerTrayCategories]: tray,
      [FeatureSwitchKey.ComposerImageCategories]: image,
    },
  });
  return chat;
}

test.each([
  { tray: true, image: false },
  { tray: false, image: true },
])(
  "Image keeps the original styles with tray=$tray and image categories=$image",
  async ({ tray, image }) => {
    await setupImagePage(tray, image);
    const panel = tray
      ? await openCreateTab("Image")
      : await openTemplateRecommendations("Image");
    const picker = within(panel);
    const style = await picker.findByLabelText("Use template Emboss & Deboss");
    expect(
      picker.queryByLabelText("Filter by category"),
    ).not.toBeInTheDocument();
    expect(
      picker.queryByLabelText("Use template Bauhaus"),
    ).not.toBeInTheDocument();
    expect(
      picker.queryByLabelText("Use template Flow Visualization"),
    ).not.toBeInTheDocument();
    click(style);
    await expectInlineTemplate("Emboss & Deboss");
  },
);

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
  { title: "Exploded View", slug: "exploded-view" },
  { title: "Technical Blueprint", slug: "technical-blueprint" },
  { title: "Wireframe 3D", slug: "wireframe-3d" },
  { title: "Cutaway View", slug: "cutaway-view" },
  { title: "Flow Visualization", slug: "flow-visualization" },
  { title: "Network Visualization", slug: "network-visualization" },
])(
  "3D & Technical sends $title with the original brief",
  async ({ title, slug }) => {
    const chat = await setupImagePage();
    const editor = await findComposerEditor();
    const brief = "Illustrate a passenger ferry.";
    await fill(editor, brief);
    click(await findAction("button", "Image"));
    const picker = await screen.findByRole("group", { name: "Image styles" });
    click(await findAction("tab", "3D & Technical", picker));
    const technical = within(
      await within(picker).findByRole("tabpanel", { name: "3D & Technical" }),
    );
    const card = technical.getByLabelText(`Use template ${title}`);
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

test("opening Image directly against an older catalog offers only available categories", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, {
      ...catalog,
      posters: undefined,
      technicalImages: undefined,
    });
  });
  await setupImagePage();
  click(await findAction("button", "Image"));
  const picker = await screen.findByRole("group", { name: "Image styles" });
  click(await findAction("tab", "Illustration", picker));
  await within(picker).findByLabelText("Use template Emboss & Deboss");
  expect(within(picker).queryByText("Poster")).not.toBeInTheDocument();
  expect(within(picker).queryByText("3D & Technical")).not.toBeInTheDocument();
});
