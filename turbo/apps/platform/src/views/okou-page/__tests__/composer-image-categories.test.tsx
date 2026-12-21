import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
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

async function startImage(brief: string, direct = false) {
  const chat = createTemplateGalleryHelpers(context).mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerImageCategories]: true },
  });
  const editor = await findComposerEditor();
  if (brief) {
    await fill(editor, brief);
  }
  if (direct) {
    click(await findAction("button", "Image"));
  }
  const picker = direct
    ? await screen.findByRole("group", { name: "Image styles" })
    : await openCreateTab("Image");
  async function choose(category: string) {
    click(await findAction("tab", category, picker));
    return within(
      await within(picker).findByRole("tabpanel", { name: category }),
    );
  }
  async function submit(id: string) {
    expect(editor).toHaveTextContent(brief);
    click(await findAction("button", "Send"));
    await waitFor(() => {
      return expect(chat.runPrompts[0]).toContain(brief);
    });
    expect(chat.selectedTemplates).toStrictEqual([
      { type: "illustration", selection: { illustrationStyleId: id } },
    ]);
  }
  return { editor, picker, choose, submit };
}

async function applyPreview(dialog: HTMLElement, title: string) {
  click(await findAction("button", "Use this template", dialog));
  const chip = await expectInlineTemplate(title);
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  return chip;
}

async function selectImageStyle(card: HTMLElement, title: string) {
  click(card);
  return applyPreview(await screen.findByRole("dialog"), title);
}

test("A brand guide can be browsed and dismissed before committing the chosen identity", async () => {
  const brief = "Use the attached logo.";
  const { choose, editor, submit } = await startImage(brief);
  const guides = await choose("Brand guides");
  const title = "Software · Folio";
  const card = await guides.findByLabelText("Preview template " + title);
  expect(guides.getAllByLabelText(/^Preview template /u)).toHaveLength(28);
  click(card);
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("1 / 6");
  click(getAction("button", "Preview next slide", dialog));
  expect(dialog).toHaveTextContent("2 / 6");
  click(getAction("button", "Preview slide 6", dialog));
  expect(dialog).toHaveTextContent("6 / 6");
  expect(
    within(dialog).getByRole("img", { name: "Page 6" }).getAttribute("src"),
  ).toContain("/folio/6.webp");
  expect(editor).not.toHaveTextContent(title);
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent(brief);
  expect(editor).not.toHaveTextContent(title);
  click(card);
  const preview = await screen.findByRole("dialog");
  expect(preview).toHaveTextContent("1 / 6");
  await applyPreview(preview, title);
  await submit("brand-guide:folio");
});

test("Switching from illustrations to posters preserves the brief and sends Bauhaus", async () => {
  const { picker, choose, submit } = await startImage(
    "Announce the summer regatta.",
  );
  const all = within(
    await within(picker).findByRole("tabpanel", { name: "All" }),
  );
  await all.findByLabelText("Preview template Bauhaus");
  const otherStyles = ["Bauhaus", "Flow Visualization", "Precision Minimalism"];
  for (const title of otherStyles) {
    expect(all.getByLabelText("Preview template " + title)).toBeInTheDocument();
  }
  expect(
    all.getByLabelText("Preview template Emboss & Deboss"),
  ).toBeInTheDocument();
  const art = await choose("Illustration");
  expect(
    art.getByLabelText("Preview template Emboss & Deboss"),
  ).toBeInTheDocument();
  for (const title of otherStyles) {
    expect(
      art.queryByLabelText("Preview template " + title),
    ).not.toBeInTheDocument();
  }
  const posters = await choose("Poster");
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
  const card = posters.getByLabelText("Preview template Bauhaus");
  expect(card.querySelector("img")?.src).toContain(
    "template-card-illustration-bauhaus-poster-512.jpg",
  );
  await selectImageStyle(card, "Bauhaus");
  await submit("image-style:bauhaus-poster");
});

test.each([
  ["Poster", "Ukiyo-e", "ukiyo-e-poster"],
  ["3D & Technical", "Exploded View", "exploded-view"],
  ["Product & Material", "Precision Minimalism", "precision-minimalism"],
])(
  "%s sends the %s style shown on its cover",
  async (category, title, slug) => {
    const { picker, choose, submit } = await startImage(
      "Illustrate a passenger ferry.",
      true,
    );
    const label = "Preview template " + title;
    const cover = (await within(picker).findByLabelText(label)).querySelector(
      "img",
    )?.src;
    const styles = await choose(category);
    const card = styles.getByLabelText(label);
    expect(card.querySelector("img")?.src).toBe(cover);
    expect(cover).toContain(`template-card-illustration-${slug}-512.jpg`);
    await selectImageStyle(card, title);
    await submit("image-style:" + slug);
  },
);

const portrait = " · Instagram · Portrait post 1080 × 1350";
async function social(brief: string) {
  const { choose, submit } = await startImage(brief);
  const gallery = await choose("Social media");
  const solar = await gallery.findByLabelText("Preview template Solar Veil");
  expect(gallery.getAllByLabelText(/^Preview template /u)).toHaveLength(16);
  await selectImageStyle(solar, "Solar Veil");
  return {
    gallery,
    solar,
    submit,
    trigger: await findAction("button", "Solar Veil" + portrait),
  };
}

test("Switching social designs does not overwrite the chosen X header size", async () => {
  const { gallery, solar, submit, trigger } = await social(
    "Introduce the new collection.",
  );
  click(trigger);
  const layout = within(await screen.findByRole("dialog"));
  click(layout.getByLabelText("X"));
  const header = layout.getByLabelText("Header 1500 × 500");
  expect(header.querySelector("img")?.src).toContain("solar-veil/header.webp");
  click(header);
  const selected = "Solar Veil · X · Header 1500 × 500";
  await findAction("button", selected);
  await selectImageStyle(
    gallery.getByLabelText("Preview template In Motion"),
    "In Motion",
  );
  const other = await findAction("button", "In Motion" + portrait);
  click(await findAction("button", "Remove template In Motion"));
  await waitFor(() => {
    return expect(other).not.toBeInTheDocument();
  });
  await selectImageStyle(solar, "Solar Veil");
  await findAction("button", selected);
  await submit("social-image:solar-veil:X:header");
});

test("Cancelling a LinkedIn preview restores focus and leaves Instagram portrait selected", async () => {
  const { trigger } = await social("");
  const user = userEvent.setup();
  await user.click(trigger);
  const dialog = await screen.findByRole("dialog");
  click(within(dialog).getByLabelText("LinkedIn"));
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  expect(trigger).toHaveAttribute("aria-expanded", "false");
  await user.keyboard("{Enter}");
  const reopened = await screen.findByRole("dialog");
  expect(
    within(reopened).getByLabelText("Portrait post 1080 × 1350"),
  ).toHaveAttribute("aria-pressed", "true");
});
