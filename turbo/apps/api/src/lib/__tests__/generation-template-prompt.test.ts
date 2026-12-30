import { WORKFLOW_TEMPLATE_ITEMS } from "@okouai/core/workflow-template-items";
import { expect, test } from "vitest";

import { buildGenerationTemplatePrompt } from "../generation-template-prompt";

test("built-in skill templates teach the new command and keep identity and confirmation", () => {
  for (const template of WORKFLOW_TEMPLATE_ITEMS) {
    const result = buildGenerationTemplatePrompt(
      { type: "workflow", selection: { workflowTemplateId: template.id } },
      { workflowAsSkills: true },
    );
    if (result.status !== "resolved") {
      throw new Error(result.message);
    }
    expect(result.prompt).toContain(
      `built-in skill template: ${template.title} (${template.id})`,
    );
    expect(result.prompt).toContain("Run okou skill guide");
    const previous = buildGenerationTemplatePrompt(
      { type: "workflow", selection: { workflowTemplateId: template.id } },
      { workflowAsSkills: false },
    );
    if (previous.status !== "resolved") {
      throw new Error(previous.message);
    }
    expect(previous.prompt).toContain("Run okou workflow guide");
    if (previous.prompt.includes("workflow or trigger command")) {
      expect(result.prompt).toContain("skill or automation command");
    }
    expect(result.prompt).toContain("Do not execute an existing skill.");
    expect(result.prompt).toContain(
      "Keep the draft without an automation until the user confirms",
    );
    expect(result.prompt).not.toContain("workflow draft");
  }
});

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
