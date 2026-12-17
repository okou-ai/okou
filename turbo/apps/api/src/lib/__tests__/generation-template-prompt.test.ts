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
