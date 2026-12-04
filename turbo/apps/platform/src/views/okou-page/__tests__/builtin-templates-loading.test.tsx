import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";

const context = testContext();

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
