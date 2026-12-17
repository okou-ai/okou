import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { screen, waitFor } from "@testing-library/react";
import { test, expect } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import {
  captureTemplateSubmission,
  deck,
  presentationPart,
} from "./template-submission-fixtures.ts";

const context = testContext();

async function openTemplatePage() {
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PresentationTemplatePage]: true },
  });
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Presentation"));
  const page = await screen.findByRole("region", { name: "Presentation" });
  return { editor, page };
}

test("presentation-template-page-001 a template opens its preview and is added only from the preview's Use", async () => {
  const { editor, page } = await openTemplatePage();
  click(await findAction("button", deck.title, page));
  const modal = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent(deck.title);
  click(await findAction("button", "Use this template", modal));
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
});

test("presentation-template-page-002 the hover Use button sends the template without opening its preview", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const sent = captureTemplateSubmission(context);
  const { editor, page } = await openTemplatePage();
  const prompt = "Create a presentation with this template.";
  await fill(editor, prompt);
  click(await findAction("button", "Use template " + deck.title, page));
  await waitFor(() => {
    expect(editor).toHaveTextContent(deck.title);
  });
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(page).toBeInTheDocument();
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text: prompt });
  expect(parts).toContainEqual(presentationPart());
});

test("presentation-template-page-003 closing the page returns to the capability cards", async () => {
  const { page } = await openTemplatePage();
  expect(queryAction("button", "Preview template " + deck.title)).toBeNull();
  click(await findAction("button", "All capabilities", page));
  await findAction("button", "Presentation");
  expect(page).not.toBeInTheDocument();
});
