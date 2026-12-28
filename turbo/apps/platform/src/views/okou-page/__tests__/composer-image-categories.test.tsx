import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockSmallTemplateCatalog } from "./template-catalog-fixtures.ts";
import {
  THREAD_ID,
  expectInlineTemplate,
  openCreateTab,
} from "./chat-composer-template-gallery-test-helpers.ts";
import {
  createImageCategoryHelpers,
  technicalStyles,
  useImage,
} from "./composer-image-categories-test-helpers.ts";

const context = testContext();
const { setupImagePage } = createImageCategoryHelpers(context);

test("Image offers plain styles when image categories are off", async () => {
  await setupImagePage(false);
  const picker = within(await openCreateTab("Image"));
  const style = await picker.findByLabelText("Use template Emboss & Deboss");
  expect(screen.queryByLabelText("Image size · Auto size")).toBeNull();
  expect(picker.queryByLabelText("Filter by category")).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Bauhaus"),
  ).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Flow Visualization"),
  ).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Precision Minimalism"),
  ).not.toBeInTheDocument();
  expect(
    picker.queryByLabelText("Use template Solar Veil"),
  ).not.toBeInTheDocument();
  expect(picker.queryByText("Brand guides")).not.toBeInTheDocument();
  click(style);
  await expectInlineTemplate("Emboss & Deboss");
});

test("Use on an image card applies the style without opening its preview", async () => {
  await setupImagePage();
  click(await findAction("button", "Image"));
  const shelf = await screen.findByRole("group", { name: "Image styles" });
  const all = await within(shelf).findByRole("tabpanel", { name: "All" });
  await userEvent.hover(getAction("button", "Preview template In Motion", all));
  click(getAction("button", "Use template In Motion", all));
  await expectInlineTemplate("In Motion");
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
});

test("brand guides preview six pages and send the chosen identity with the draft", async () => {
  const chat = await setupImagePage();
  const editor = await findComposerEditor();
  await fill(editor, "Use the attached logo.");
  const panel = await openCreateTab("Image");
  const title = "Software · Folio";
  const label = `Preview template ${title}`;
  await within(panel).findByLabelText(label);
  click(await findAction("tab", "Brand guides", panel));
  const guides = within(
    await within(panel).findByRole("tabpanel", { name: "Brand guides" }),
  );
  expect(guides.getAllByLabelText(/^Preview template /u)).toHaveLength(28);
  const card = guides.getByLabelText(label);
  expect(card).toHaveTextContent(title);
  click(card);
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("1 / 6");
  click(await findAction("button", "Preview next slide", dialog));
  expect(dialog).toHaveTextContent("2 / 6");
  click(await findAction("button", "Preview slide 6", dialog));
  expect(dialog).toHaveTextContent("6 / 6");
  expect(within(dialog).getByRole("img", { name: "Page 6" })).toHaveAttribute(
    "src",
    "https://static.vm0.io/vm0/artifact-templates/illustration/brand-guides-v1/folio/6.webp",
  );
  expect(editor).not.toHaveTextContent(title);
  await userEvent.setup().keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Use the attached logo.");
  expect(editor).not.toHaveTextContent(title);
  click(card);
  const reopened = await screen.findByRole("dialog");
  expect(reopened).toHaveTextContent("1 / 6");
  click(await findAction("button", "Use this template", reopened));
  await expectInlineTemplate(title);
  click(await findAction("button", "Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      {
        type: "illustration",
        selection: { illustrationStyleId: "brand-guide:folio" },
      },
    ]);
  });
});

test("brand guide swipes advance only for the same finger in the current preview", async () => {
  await setupImagePage();
  const panel = await openCreateTab("Image");
  const preview = await within(panel).findByLabelText(
    "Preview template Software · Folio",
  );
  const open = () => {
    click(preview);
    return screen.findByRole("group", {
      name: "Software · Folio slide preview",
    });
  };
  function finger(identifier: number, clientX: number, clientY: number) {
    const points = [{ identifier, clientX, clientY }];
    return Object.assign(points, {
      item(index: number) {
        return points[index] ?? null;
      },
    });
  }
  const gallery = await open();
  const start = { touches: finger(1, 200, 80) };
  const left = { touches: [], changedTouches: finger(1, 70, 85) };
  fireEvent.touchStart(gallery, start);
  fireEvent.touchEnd(gallery, left);
  expect(gallery).toHaveTextContent("2 / 6");
  fireEvent.touchStart(gallery, start);
  fireEvent.touchEnd(gallery, {
    touches: [],
    changedTouches: finger(2, 70, 85),
  });
  expect(gallery).toHaveTextContent("2 / 6");
  fireEvent.touchStart(gallery, start);
  fireEvent.touchEnd(gallery, {
    touches: [],
    changedTouches: finger(1, 130, 240),
  });
  expect(gallery).toHaveTextContent("2 / 6");
  fireEvent.touchStart(gallery, start);
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(gallery).not.toBeInTheDocument();
  });
  const reopened = await open();
  fireEvent.touchEnd(reopened, left);
  expect(reopened).toHaveTextContent("1 / 6");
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
  await picker.findByLabelText("Preview template Bauhaus");
  expect(
    picker.getByLabelText("Preview template Flow Visualization"),
  ).toBeInTheDocument();
  expect(
    picker.getByLabelText("Preview template Precision Minimalism"),
  ).toBeInTheDocument();
  expect(
    picker.getByLabelText("Preview template Emboss & Deboss"),
  ).toBeInTheDocument();
  expect(within(tabs).queryByText("Custom")).not.toBeInTheDocument();

  click(getAction("tab", "Illustration", tabs));
  const illustrations = within(
    await picker.findByRole("tabpanel", { name: "Illustration" }),
  );
  expect(
    illustrations.getByLabelText("Preview template Emboss & Deboss"),
  ).toBeInTheDocument();
  expect(
    illustrations.queryByLabelText("Preview template Bauhaus"),
  ).not.toBeInTheDocument();
  expect(
    illustrations.queryByLabelText("Preview template Flow Visualization"),
  ).not.toBeInTheDocument();
  expect(
    illustrations.queryByLabelText("Preview template Precision Minimalism"),
  ).not.toBeInTheDocument();

  click(getAction("tab", "Poster", tabs));
  const posters = within(
    await picker.findByRole("tabpanel", { name: "Poster" }),
  );
  expect(
    posters.getAllByLabelText(/^Preview template /u).map((card) => {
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
    "Screen Print",
  ]);
  const bauhaus = posters.getByLabelText("Preview template Bauhaus");
  expect(bauhaus.querySelector("img")?.src).toContain(
    "template-card-illustration-bauhaus-poster-512.jpg",
  );
  await useImage(bauhaus);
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

test("3D & Technical shows all twelve styles in order with matching All covers", async () => {
  await setupImagePage();
  const panel = await openCreateTab("Image");
  const picker = within(panel);
  const titles = technicalStyles.map(({ title }) => {
    return title;
  });
  const all = within(await picker.findByRole("tabpanel", { name: "All" }));
  const allTitles = all.getAllByLabelText(/^Preview template /u).map((card) => {
    return card.textContent;
  });
  const start = allTitles.indexOf("Exploded View");
  expect(allTitles.slice(start, start + titles.length)).toStrictEqual(titles);
  const covers = titles.map((title) => {
    return all.getByLabelText(`Preview template ${title}`).querySelector("img")
      ?.src;
  });

  click(getAction("tab", "3D & Technical", panel));
  const technical = within(
    await picker.findByRole("tabpanel", { name: "3D & Technical" }),
  );
  const cards = technical.getAllByLabelText(/^Preview template /u);
  expect(
    cards.map((card) => {
      return card.textContent;
    }),
  ).toStrictEqual(titles);
  expect(
    cards.map((card) => {
      return card.querySelector("img")?.src;
    }),
  ).toStrictEqual(covers);
});

test("Product & Material shows the eighteen styles in order", async () => {
  await setupImagePage();
  const panel = await openCreateTab("Image");
  const picker = within(panel);
  const allTitles = picker
    .getAllByLabelText(/^Preview template /u)
    .map((card) => {
      return card.textContent;
    });
  const productMaterialOrder = [
    "Precision Minimalism",
    "Functional Design",
    "Glassmorphism",
    "Cyber Minimalism",
    "Liquid Metal",
    "Anodized Aluminium",
    "Brushed Metal",
    "Glazed Ceramic",
    "Translucent Resin",
    "Fluted Glass",
    "Soft Textile",
    "Carbon Fiber",
    "Natural Wood",
    "Grained Leather",
    "Frosted Glass",
    "Silk Satin",
    "Pearlescent Finish",
    "Embossed Paper",
  ];
  const expectedBatchTitles = ["Screen Print", ...productMaterialOrder];
  expect(
    expectedBatchTitles.map((title) => {
      return [
        title,
        allTitles.filter((candidate) => {
          return candidate === title;
        }).length,
      ];
    }),
  ).toStrictEqual(
    expectedBatchTitles.map((title) => {
      return [title, 1];
    }),
  );
  const productMaterialStart = allTitles.indexOf(productMaterialOrder[0]);
  expect(
    allTitles.slice(
      productMaterialStart,
      productMaterialStart + productMaterialOrder.length,
    ),
  ).toStrictEqual(productMaterialOrder);
  const tabs = await picker.findByRole("tablist", {
    name: "Filter by category",
  });
  click(getAction("tab", "Product & Material", tabs));
  const productMaterial = within(
    await picker.findByRole("tabpanel", { name: "Product & Material" }),
  );
  expect(
    productMaterial.getAllByLabelText(/^Preview template /u).map((card) => {
      return card.textContent;
    }),
  ).toStrictEqual(productMaterialOrder);
});

async function chooseHeader() {
  click(await findAction("button", "Image size · Auto size"));
  const dialog = within(
    await screen.findByRole("dialog", { name: "Image size" }),
  );
  click(dialog.getByLabelText("X"));
  click(dialog.getByLabelText("Header 1500 × 500"));
  return findAction("button", "Image size · X · 1500 × 500");
}

// Opening Create can select Presentation first, which would clear the size.
async function openImageDirectly(brief = "") {
  await fill(await findComposerEditor(), `${brief} /image`.trimStart());
  const menu = await screen.findByTestId("slash-workflow-menu");
  click(await findFastControl("button", /^Image\b/u, menu));
}

test("a size applies to one image without a template and the next starts on Auto", async () => {
  mockSmallTemplateCatalog(context);
  const chat = await setupImagePage(true, `/chats/${THREAD_ID}`);
  const brief = "Introduce the new collection.";
  await openImageDirectly(brief);
  await chooseHeader();
  click(await findAction("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts).toStrictEqual([brief]);
    expect(chat.selectedTemplates).toStrictEqual([]);
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      expect.objectContaining({
        type: "additional_info",
        text: expect.stringContaining("1500x500 px (X header)"),
      }),
    );
    expect(screen.queryByLabelText("Remove Image")).not.toBeInTheDocument();
  });
  await openImageDirectly();
  await findAction("button", "Image size · Auto size");
});

test("replacing or removing a social design keeps the size selected in Image", async () => {
  const chat = await setupImagePage();
  const editor = await findComposerEditor();
  const brief = "Introduce the new collection.";
  await fill(editor, brief);
  const panel = await openCreateTab("Image");
  click(await findAction("tab", "Social media", panel));
  const cards = within(
    await within(panel).findByRole("tabpanel", { name: "Social media" }),
  );
  expect(cards.getAllByLabelText(/^Preview template /u)).toHaveLength(16);
  await useImage(cards.getByLabelText("Preview template In Motion"));
  await expectInlineTemplate("In Motion");
  await chooseHeader();
  await useImage(cards.getByLabelText("Preview template Solar Veil"));
  await expectInlineTemplate("Solar Veil");
  expect(editor).not.toHaveTextContent("In Motion");
  click(await findAction("button", "Remove template Solar Veil"));
  await waitFor(() => {
    expect(editor).not.toHaveTextContent("Solar Veil");
  });
  await findAction("button", "Image size · X · 1500 × 500");
  await useImage(cards.getByLabelText("Preview template Solar Veil"));
  await expectInlineTemplate("Solar Veil");
  expect(editor).toHaveTextContent(brief);
  click(await findAction("button", "Send"));
  await waitFor(() => {
    expect(chat.runPrompts[0]).toContain(brief);
    expect(chat.selectedTemplates).toStrictEqual([
      {
        type: "illustration",
        selection: { illustrationStyleId: "social-image:solar-veil" },
      },
    ]);
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      expect.objectContaining({
        type: "additional_info",
        text: expect.stringContaining("1500x500 px (X header)"),
      }),
    );
  });
});

test("Escape cancels browsing and Auto clears the chosen size", async () => {
  mockSmallTemplateCatalog(context);
  const chat = await setupImagePage();
  await fill(await findComposerEditor(), "Draw an ocean.");
  await openCreateTab("Image");
  const trigger = await chooseHeader();
  const user = userEvent.setup({ delay: null });
  await user.click(trigger);
  const dialog = await screen.findByRole("dialog");
  await user.click(within(dialog).getByLabelText("LinkedIn"));
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
    expect(trigger).toHaveAttribute("aria-expanded", "false");
  });
  await user.keyboard("{Enter}");
  const reopened = within(await screen.findByRole("dialog"));
  expect(reopened.getByLabelText("Header 1500 × 500")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(reopened.getByText("Auto size"));
  await findAction("button", "Image size · Auto size");
  click(await findAction("button", "Send"));
  await waitFor(() => {
    expect(chat.sentMessages[0]?.parts).toContainEqual(
      expect.objectContaining({
        type: "additional_info",
        text: "Create an image.",
      }),
    );
  });
});

test("on mobile the model and size open independently and show the selected ratio", async () => {
  mockSmallTemplateCatalog(context);
  context.mocks.browser.matchMedia((query) => {
    return query === "(width < 640px)";
  });
  await setupImagePage(true, "/?compose=1");
  await openCreateTab("Image");
  const model = await findAction("button", "Image generation");
  await waitFor(() => {
    expect(model).toBeEnabled();
  });
  click(model);
  const drawer = within(
    await screen.findByRole("dialog", { name: "Image generation" }),
  );
  click(drawer.getByText("Qwen Image 3"));
  await waitFor(() => {
    expect(model).toHaveTextContent("Qwen Image 3");
  });
  click(await findAction("button", "Image size · Auto size"));
  const size = within(
    await screen.findByRole("dialog", { name: "Image size" }),
  );
  click(size.getByLabelText("Portrait post 1080 × 1350"));
  const selected = await findAction(
    "button",
    "Image size · Instagram · 1080 × 1350",
  );
  expect(selected).toHaveTextContent("4:5");
  expect(model).toHaveTextContent("Qwen Image 3");
  click(await findAction("button", "Remove Image"));
  await openCreateTab("Image");
  await findAction("button", "Image size · Auto size");
});

test("switching Image categories resets scroll position and returning to Image starts on All", async () => {
  await setupImagePage();
  const panel = await openCreateTab("Image");
  const picker = within(panel);
  const all = await picker.findByRole("tabpanel", { name: "All" });
  await within(all).findByLabelText("Preview template Bauhaus");
  const viewport = () => {
    return all.querySelector<HTMLElement>(
      '[data-slot="scroll-area-viewport"]',
    )!;
  };
  viewport().scrollTop = 180;
  fireEvent.scroll(viewport());

  click(getAction("tab", "Poster", panel));
  const posters = await picker.findByRole("tabpanel", { name: "Poster" });
  expect(
    posters.querySelector<HTMLElement>('[data-slot="scroll-area-viewport"]')!
      .scrollTop,
  ).toBe(0);
  expect(
    within(posters).getByLabelText("Preview template Bauhaus"),
  ).toBeInTheDocument();
  expect(
    within(posters).queryByLabelText("Preview template Emboss & Deboss"),
  ).not.toBeInTheDocument();

  click(await findAction("button", "Remove Image"));
  const reopened = await openCreateTab("Image");
  expect(getAction("tab", "All", reopened)).toHaveAttribute(
    "aria-selected",
    "true",
  );
  await within(reopened).findByRole("tabpanel", { name: "All" });
});
