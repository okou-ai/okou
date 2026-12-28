import { expect, test } from "vitest";

import { buildGenerationTemplatePrompt } from "../generation-template-prompt";

function websitePrompt(websiteTemplateId: string): string {
  const result = buildGenerationTemplatePrompt({
    type: "website",
    selection: { websiteTemplateId },
  });
  if (result.status !== "resolved") {
    throw new Error(result.message);
  }
  return result.prompt;
}

test("an original Website Studio template keeps the shared compose and verify workflow", () => {
  const prompt = websitePrompt("website-template:black-slabs");

  expect(prompt).toContain(
    "okou resource pull template:black-slabs --dir ./generated/resources",
  );
  expect(prompt).toContain("node tools/compose.mjs <section-ids...>");
  expect(prompt).toContain("bash checks/verify.sh index.html qa");
});

test("an industry website template follows its own package skill", () => {
  const prompt = websitePrompt("website-template:culture-stickerbomb");

  expect(prompt).toContain(
    "- Template: Stickerbomb (website-template:culture-stickerbomb)",
  );
  expect(prompt).toContain(
    "okou resource pull template:culture-stickerbomb --dir ./generated/resources",
  );
  expect(prompt).toContain(
    "Read ./generated/resources/culture-stickerbomb/SKILL.md before authoring and follow its steps for content, images, build, checks and staging",
  );
  expect(prompt).toContain("tools/stage.mjs");
  expect(prompt).toContain("--preview ./generated/previews/cover.png --json");
  expect(prompt).not.toContain("compose.mjs");
  expect(prompt).not.toContain("checks/verify.sh");
});

test("a social design supplies one reference without fixing the output size", () => {
  const result = buildGenerationTemplatePrompt({
    type: "illustration",
    selection: { illustrationStyleId: "social-image:solar-veil" },
  });
  expect(result).toMatchObject({
    status: "resolved",
    prompt: expect.stringContaining(
      "--image-url https://static.vm0.io/vm0/artifact-templates/illustration/social-v1/solar-veil/feed.webp",
    ),
  });
  expect(result).toMatchObject({
    prompt: expect.not.stringContaining("1080x1350"),
  });
  expect(
    buildGenerationTemplatePrompt({
      type: "illustration",
      selection: { illustrationStyleId: "social-image:unknown" },
    }),
  ).toMatchObject({ status: "invalid" });
});

test("social placements bind the known composition and requested pixel size", () => {
  const template = {
    type: "illustration",
    selection: { illustrationStyleId: "social-image:solar-veil:X:header" },
  } as const;
  const result = buildGenerationTemplatePrompt(template);
  expect(result).toMatchObject({
    status: "resolved",
    prompt: expect.stringContaining("1500x500"),
  });
  expect(result).toMatchObject({
    prompt: expect.stringContaining(
      "--image-url https://static.vm0.io/vm0/artifact-templates/illustration/social-v1/solar-veil/header.webp",
    ),
  });
  expect(
    buildGenerationTemplatePrompt(template, {
      includeManagedImageInstructions: false,
    }),
  ).toMatchObject({ prompt: expect.not.stringContaining("okou generate") });
  expect(
    buildGenerationTemplatePrompt({
      ...template,
      selection: {
        illustrationStyleId: "social-image:solar-veil:X:header:invalid",
      },
    }),
  ).toMatchObject({ status: "invalid" });
});

test("a brand guide uses exactly the selected reference set and preserves the user's logo", () => {
  const template = {
    type: "illustration",
    selection: { illustrationStyleId: "brand-guide:folio" },
  } as const;
  const result = buildGenerationTemplatePrompt(template);
  expect(result.status).toBe("resolved");
  if (result.status === "resolved") {
    expect(result.prompt).toContain("1600x900");
    expect(result.prompt).toContain("Preserve the supplied logo");
    expect(
      result.prompt.match(/brand-guides-v1\/folio\/\d\.webp/gu),
    ).toHaveLength(6);
  }
  expect(
    buildGenerationTemplatePrompt(template, {
      includeManagedImageInstructions: false,
    }),
  ).toMatchObject({
    prompt: expect.not.stringContaining("okou generate"),
  });
  expect(
    buildGenerationTemplatePrompt({
      ...template,
      selection: { illustrationStyleId: "brand-guide:folio/other" },
    }),
  ).toMatchObject({ status: "invalid" });
});

test("an HTML-only built-in presentation template delivers HTML first and asks to convert only when PPTX is preferred", () => {
  const withPptxPreference = buildGenerationTemplatePrompt({
    type: "presentation",
    selection: {
      templateId: "template:html-ppt-chalkboard",
      outputFormat: "pptx",
    },
  });
  expect(withPptxPreference.status).toBe("resolved");
  if (withPptxPreference.status === "resolved") {
    expect(withPptxPreference.prompt).toContain("okou host");
    expect(withPptxPreference.prompt).toContain(
      "asking whether the user would like to convert it to PPTX",
    );
    expect(withPptxPreference.prompt).toContain(
      "okou presentation screenshot --input deck.pptx --out <preview-dir>",
    );
  }

  const withHtmlPreference = buildGenerationTemplatePrompt({
    type: "presentation",
    selection: {
      templateId: "template:html-ppt-chalkboard",
      outputFormat: "html",
    },
  });
  expect(withHtmlPreference.status).toBe("resolved");
  if (withHtmlPreference.status === "resolved") {
    expect(withHtmlPreference.prompt).toContain("okou host");
    expect(withHtmlPreference.prompt).not.toContain(
      "asking whether the user would like to convert it to PPTX",
    );
  }
});
