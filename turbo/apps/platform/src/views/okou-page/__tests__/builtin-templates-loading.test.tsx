import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";

const context = testContext();

function countSkeletons(container: HTMLElement): number {
  return container.querySelectorAll('[data-slot="template-card-skeleton"]')
    .length;
}

test("built-in templates are not fetched on homepage load and are cached across shelves", async () => {
  let requests = 0;
  const payload = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    requests += 1;
    return respond(200, payload);
  });

  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await screen.findByLabelText("Message");
  const explore = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  expect(requests).toBe(0);

  const create = within(explore).getByRole("region", { name: "Create" });
  await userEvent.click(await findAction("button", "Presentation", create));
  await screen.findByRole("group", { name: "Presentation templates" });
  await findAction("button", payload.presentations[0]!.title);
  expect(requests).toBe(1);

  const types = await screen.findByRole("radiogroup", { name: "Create" });
  await userEvent.click(await within(types).findByText("Document"));
  await screen.findByRole("group", { name: "Document templates" });
  await findAction("button", `Use template ${payload.documents[0]!.title}`);
  expect(requests).toBe(1);
});

test("template shelves show two rows of skeleton placeholders while built-in templates load", async () => {
  const payload = buildBuiltinTemplatesResponse();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, payload);
  });

  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await screen.findByLabelText("Message");
  const explore = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  const create = within(explore).getByRole("region", { name: "Create" });
  await userEvent.click(await findAction("button", "Presentation", create));

  const presentationShelf = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  expect(presentationShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(presentationShelf)).toBe(7);

  const types = await screen.findByRole("radiogroup", { name: "Create" });
  await userEvent.click(await within(types).findByText("Document"));
  const documentShelf = await screen.findByRole("group", {
    name: "Document templates",
  });
  expect(documentShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(documentShelf)).toBe(7);

  await userEvent.click(await within(types).findByText("Website"));
  const websiteShelf = await screen.findByRole("group", {
    name: "Website templates",
  });
  expect(websiteShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(websiteShelf)).toBe(8);

  await userEvent.click(await within(types).findByText("Image"));
  const imageShelf = await screen.findByRole("group", {
    name: "Image styles",
  });
  expect(imageShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(imageShelf)).toBe(13);

  gate.resolve();
  await findAction("button", `Use template ${payload.illustrations[0]!.title}`);
  await waitFor(() => {
    expect(imageShelf).not.toHaveAttribute("aria-busy");
    expect(countSkeletons(imageShelf)).toBe(0);
  });
});
