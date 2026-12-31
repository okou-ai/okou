import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { customConnectorByIdContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { customConnector } from "./connector-page-test-helpers.ts";

const context = testContext();
const iconDataUrl =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADIElEQVR4nO3UIQEAIBDAwA9DM+ITAmIgduL81Gbtc4Gm+R0A/GMAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEPYABXQkoLRiQbcAAAAASUVORK5CYII=";

test("an OAuth callback identifies the connected custom connector and retains its ID for refresh", async () => {
  const connector = customConnector({ displayName: "Acme API", iconDataUrl });
  const attemptId = crypto.randomUUID();
  const ticket = "t".repeat(43);
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    ({ body, respond }) => {
      expect(body).toStrictEqual({
        target: { kind: "custom" },
        query: { code: "granted-code", state: "consented-state" },
      });
      return respond(200, { attemptId, ticket });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, respond }) => {
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      return respond(200, {
        status: "success",
        username: null,
        customConnectorId: connector.id,
      });
    },
  );
  context.mocks.api(customConnectorByIdContract.get, ({ respond }) => {
    return respond(200, connector);
  });
  await setupPage({
    context,
    path: "/connectors/custom/callback?code=granted-code&state=consented-state",
  });
  await screen.findByRole("heading", { name: "Acme API connected" });
  const icon = screen.getByRole("img", { name: "Acme API" });
  expect(icon).toHaveAttribute("src", iconDataUrl);
  expect(icon).toHaveAttribute("width", "38");
  expect(icon).toHaveAttribute("height", "38");
  const result = new URL(location.href);
  expect(result.pathname).toBe("/connectors/custom/callback/success");
  expect(result.searchParams.get("customConnectorId")).toBe(connector.id);
  expect(result.searchParams.has("code")).toBeFalsy();
  expect(result.searchParams.has("state")).toBeFalsy();
});

test.each(["success", "error"] as const)(
  "a refreshed %s receipt recovers the custom connector's uploaded icon",
  async (status) => {
    const connector = customConnector({ displayName: "Acme API", iconDataUrl });
    context.mocks.api(customConnectorByIdContract.get, ({ respond }) => {
      return respond(200, connector);
    });
    await setupPage({
      context,
      path: `/connectors/custom/callback/${status}?customConnectorId=${connector.id}&message=Access+denied`,
    });
    await screen.findByRole("heading", {
      name:
        status === "success"
          ? "Acme API connected"
          : "Couldn’t connect Acme API",
    });
    expect(screen.getByRole("img", { name: "Acme API" })).toHaveAttribute(
      "src",
      iconDataUrl,
    );
    expect(screen.queryByText("Close window")).not.toBeInTheDocument();
    expect(
      screen.queryByText("Reconnect", { selector: "a" })?.getAttribute("href"),
    ).toBe(status === "error" ? "/connectors?scope=custom" : undefined);
    expect(
      screen.getByText("Return to Okou", { selector: "a" }),
    ).toHaveAttribute("href", "/");
  },
);

test("a custom connector without an uploaded icon uses its initial avatar", async () => {
  const connector = customConnector({
    displayName: "Acme API",
    iconDataUrl: null,
  });
  context.mocks.api(customConnectorByIdContract.get, ({ respond }) => {
    return respond(200, connector);
  });
  await setupPage({
    context,
    path: `/connectors/custom/callback/success?customConnectorId=${connector.id}`,
  });
  await screen.findByRole("heading", { name: "Acme API connected" });
  expect(screen.getByLabelText("Acme API")).toHaveTextContent("A");
});

test("an unavailable connector leaves the receipt and a generic connector icon usable", async () => {
  context.mocks.api(customConnectorByIdContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Custom connector not found" },
    });
  });
  await setupPage({
    context,
    path: `/connectors/custom/callback/success?customConnectorId=${crypto.randomUUID()}`,
  });
  await screen.findByRole("heading", { name: "Custom connector connected" });
  expect(
    screen.getByRole("img", { name: "Custom connector" }),
  ).toBeInTheDocument();
  expect(screen.getByText("Return to Okou", { selector: "a" })).toHaveAttribute(
    "href",
    "/",
  );
});

test.each(["", `?customConnectorId=${crypto.randomUUID()}`])(
  "a signed-out receipt shows a generic connector icon with query %s",
  async (query) => {
    await setupPage({
      context,
      auth: null,
      path: `/connectors/custom/callback/success${query}`,
    });
    await screen.findByRole("heading", { name: "Custom connector connected" });
    expect(
      screen.getByRole("img", { name: "Custom connector" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Return to Okou", { selector: "a" }),
    ).toHaveAttribute("href", "/");
  },
);
