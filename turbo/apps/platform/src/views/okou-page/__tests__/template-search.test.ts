import { expect, test } from "vitest";
import { matchesTemplateQuery } from "../template-search.ts";

test("an empty or blank search matches every template", () => {
  expect(matchesTemplateQuery("", "Liquid Metal")).toBeTruthy();
  expect(matchesTemplateQuery("   ", "Liquid Metal")).toBeTruthy();
});

test("every word must appear in the name or one of its terms", () => {
  expect(matchesTemplateQuery("metal", "Liquid Metal")).toBeTruthy();
  expect(matchesTemplateQuery("LIQ met", "Liquid Metal")).toBeTruthy();
  expect(matchesTemplateQuery("metal glass", "Liquid Metal")).toBeFalsy();
  const invoice = matchesTemplateQuery("invoice", "Studio billing", [
    "Invoice",
  ]);
  expect(invoice).toBeTruthy();
  const slug = matchesTemplateQuery("ambient", "Fluted Glass", [
    "ambient-fluted",
  ]);
  expect(slug).toBeTruthy();
});

test("letters can begin the name's initials", () => {
  expect(matchesTemplateQuery("lm", "Liquid Metal")).toBeTruthy();
  expect(matchesTemplateQuery("cc", "Candy charts")).toBeTruthy();
  expect(matchesTemplateQuery("ml", "Liquid Metal")).toBeFalsy();
  // Initials come from the name only, not from its other terms.
  const fromTerms = matchesTemplateQuery("xy", "Liquid Metal", ["x-ray yard"]);
  expect(fromTerms).toBeFalsy();
});

test("case and accents do not matter", () => {
  expect(matchesTemplateQuery("cafe", "Café Menu")).toBeTruthy();
  expect(matchesTemplateQuery("CAFÉ", "cafe menu")).toBeTruthy();
});

test("names written without spaces match by substring", () => {
  expect(matchesTemplateQuery("报告", "数据报告")).toBeTruthy();
  expect(matchesTemplateQuery("报表", "数据报告")).toBeFalsy();
});
