import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  customConnectorByIdContract,
  customConnectorsContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  customConnector,
  mockCustomConnectorStory,
} from "./connector-page-test-helpers.ts";

const context = testContext();
const path = "/connectors?scope=custom";
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.CustomConnectorSharing]: true,
});
test("members can create and only Save commits a change from the access badge", async () => {
  let access = {
    mode: "editor" as "viewer" | "editor" | "private",
    owner: true,
  };
  const changes: string[] = [];
  mockCustomConnectorStory(context);
  context.mocks.data.org({
    id: "org_default",
    name: "Default Org",
    role: "member",
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [{ ...customConnector(), access }] });
  });
  context.mocks.api(customConnectorByIdContract.share, ({ body, respond }) => {
    changes.push(body.mode);
    access = { ...access, mode: body.mode };
    return respond(204);
  });
  await setupPage({ context, path, featureSwitches });
  const audience = await findFastControl("button", "Default Org · Can edit");
  expect(audience).not.toHaveTextContent("Default Org");
  expect(screen.queryByLabelText("Can edit")).toBeNull();
  click(audience);
  const dialog = await screen.findByRole("dialog");
  const controls = within(dialog);
  expect(controls.queryByText("Save")).toBeNull();
  expect(controls.queryByText("Cancel")).toBeNull();
  const role = controls.getByRole("combobox", { name: "Workspace" });
  click(role);
  click(screen.getByRole("option", { name: "Can view" }));
  await findFastControl("button", "Save", dialog);
  await findFastControl("button", "Cancel", dialog);
  click(role);
  click(screen.getByRole("option", { name: "Can edit" }));
  expect(controls.queryByText("Save")).toBeNull();
  expect(controls.queryByText("Cancel")).toBeNull();
  click(within(dialog).getByRole("combobox", { name: "Access" }));
  click(screen.getByRole("option", { name: "Only me" }));
  click(await findFastControl("button", "Cancel", dialog));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(changes).toStrictEqual([]);
  await expect(
    findFastControl("button", "New custom connector"),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "More options"));
  click(await findFastControl("menuitem", "Share"));
  const reopened = await screen.findByRole("dialog");
  click(within(reopened).getByRole("combobox", { name: "Access" }));
  click(screen.getByRole("option", { name: "Only me" }));
  click(await findFastControl("button", "Save", reopened));
  await findFastControl("button", "Only me");
  expect(changes).toStrictEqual(["private"]);
});
test("shared editors can edit but cannot delete or change access", async () => {
  const connector = {
    ...customConnector(),
    access: { owner: false, mode: "editor" as const },
  };
  mockCustomConnectorStory(context, [{ connector }]);
  const updates: unknown[] = [];
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    updates.push(body);
    return respond(200, { ...connector, storageVersion: 2 });
  });
  await setupPage({ context, path, featureSwitches });
  click(await findFastControl("button", "More options"));
  const edit = await findFastControl("menuitem", "Edit");
  expect(queryAllByRoleFast("menuitem")).toHaveLength(1);
  click(edit);
  const dialog = await screen.findByRole("dialog");
  const prefix = "https://other.example.test/";
  await fill(
    within(dialog).getByPlaceholderText("https://api.acme.com/v1/"),
    prefix,
  );
  click(await findFastControl("button", "Save", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(updates).toMatchObject([{ prefixTemplates: [prefix] }]);
  expect(updates[0]).not.toHaveProperty("storageVersion");
});

test("viewers see one status icon without sharing controls or a management menu", async () => {
  mockCustomConnectorStory(context, [
    {
      connector: {
        ...customConnector(),
        access: { owner: false, mode: "viewer" },
      },
    },
  ]);
  await setupPage({ context, path, featureSwitches });
  const badge = await screen.findByRole("img", { name: / · Can view$/ });
  expect(screen.queryByLabelText("More options")).toBeNull();
  click(badge);
  expect(screen.queryByRole("dialog")).toBeNull();
});
