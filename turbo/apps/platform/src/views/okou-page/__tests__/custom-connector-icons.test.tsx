import { mockReview } from "./chat-action-fixture.ts";
import {
  customConnectorByIdContract,
  customConnectorsContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  customConnector,
  getConnectorAction,
  mockCustomConnectorStory,
} from "./connector-page-test-helpers.ts";

const context = testContext();
const iconDataUrl =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADIElEQVR4nO3UIQEAIBDAwA9DM+ITAmIgduL81Gbtc4Gm+R0A/GMAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEPYABXQkoLRiQbcAAAAASUVORK5CYII=";

async function edit() {
  click(getConnectorAction("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  return await screen.findByRole("dialog");
}

test("uploads, previews and saves an icon without changing credential version", async () => {
  let connector = customConnector({ displayName: "Icon API" });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    expect(body.storageVersion).toBeUndefined();
    connector = { ...connector, iconDataUrl: body.iconDataUrl };
    return respond(200, connector);
  });
  context.mocks.browser.imageDimensions({ width: 800, height: 400 });
  context.mocks.browser.canvasRendering(iconDataUrl);
  await setupPage({ context, path: "/connectors?scope=custom" });
  await screen.findByText("Icon API");
  const dialog = await edit();
  const input = within(dialog).getByLabelText("Upload icon");
  await userEvent.upload(
    input,
    new File(["source image"], "logo.png", { type: "image/png" }),
  );
  const preview = await within(dialog).findByRole("img", { name: "Icon API" });
  expect(preview).toHaveAttribute("src", iconDataUrl);
  expect(preview).toHaveAttribute("width", "40");
  expect(input).not.toHaveAttribute("aria-describedby");
  const save = getConnectorAction("button", "Save", dialog);
  await waitFor(() => {
    expect(save).toBeEnabled();
  });
  click(save);
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  const saved = await screen.findByRole("img", { name: "Icon API" });
  expect(saved).toHaveAttribute("src", iconDataUrl);
  expect(saved).toHaveAttribute("width", "20");
});

test("removes an uploaded icon and persists the default avatar", async () => {
  let connector = customConnector({
    displayName: "Removable API",
    iconDataUrl,
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    expect(body.iconDataUrl).toBeNull();
    connector = { ...connector, iconDataUrl: null };
    return respond(200, connector);
  });
  await setupPage({ context, path: "/connectors?scope=custom" });
  await screen.findByRole("img", { name: "Removable API" });
  const dialog = await edit();
  const uploadLabel = within(dialog)
    .getByLabelText("Upload icon")
    .closest("label");
  if (!uploadLabel) {
    throw new Error("Expected the icon upload label");
  }
  await userEvent.hover(uploadLabel);
  click(getConnectorAction("button", "Remove", dialog));
  expect(
    within(dialog).queryByRole("img", { name: "Removable API" }),
  ).not.toBeInTheDocument();
  const save = getConnectorAction("button", "Save", dialog);
  await waitFor(() => {
    expect(save).toBeEnabled();
  });
  click(save);
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  expect(
    screen.queryByRole("img", { name: "Removable API" }),
  ).not.toBeInTheDocument();
});

test("shows the uploaded icon at the full connector size before authorization", async () => {
  const connector = customConnector({
    displayName: "Linked API",
    slug: "_icon-api",
    iconDataUrl,
  });
  mockCustomConnectorStory(context, [{ connector }]);
  await setupPage({
    context,
    host: "app.okou.ai",
    path: mockReview(context, {
      actionType: "connector.connect",
      arguments: { connectorSlug: connector.slug },
    }),
  });
  const icon = await screen.findByRole("img", { name: "Linked API" });
  expect(icon).toHaveAttribute("src", iconDataUrl);
  expect(icon).toHaveAttribute("width", "40");
  expect(icon).toHaveAttribute("height", "40");
});

test("rejects a too-small image while preserving the saved icon", async () => {
  const connector = customConnector({
    displayName: "Existing icon",
    iconDataUrl,
  });
  mockCustomConnectorStory(context, [{ connector }]);
  context.mocks.browser.imageDimensions({ width: 16, height: 64 });
  await setupPage({ context, path: "/connectors?scope=custom" });
  await screen.findByRole("img", { name: "Existing icon" });
  const dialog = await edit();
  await userEvent.upload(
    within(dialog).getByLabelText("Upload icon"),
    new File(["small image"], "small.png", { type: "image/png" }),
  );
  const error = await within(dialog).findByRole("alert");
  expect(error).toHaveTextContent(
    "Choose an image between 32 and 4096 px on each side.",
  );
  expect(
    within(dialog).getByRole("img", { name: "Existing icon" }),
  ).toHaveAttribute("src", iconDataUrl);
});

test("closing an editor cancels image decoding and preserves the next draft", async () => {
  mockCustomConnectorStory(context, [
    { connector: customConnector({ displayName: "Pending icon" }) },
  ]);
  context.mocks.browser.imageDimensions("pending");
  await setupPage({ context, path: "/connectors?scope=custom" });
  await screen.findByText("Pending icon");
  const dialog = await edit();
  await userEvent.upload(
    within(dialog).getByLabelText("Upload icon"),
    new File(["pending image"], "logo.png", { type: "image/png" }),
  );
  expect(getConnectorAction("button", "Save", dialog)).toBeDisabled();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  const next = await edit();
  expect(within(next).getByLabelText("Upload icon")).toBeEnabled();
  expect(within(next).queryByRole("img")).not.toBeInTheDocument();
});
