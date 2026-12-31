import { mockAccountDirectory } from "../../../mocks/handlers/connector-sync-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorNoAuthGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { screen, within } from "@testing-library/react";
import { test, expect } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { setupPage, click } from "../../../__tests__/page-helper.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { RUN_THREAD_ID } from "./chat-capability-test-helpers.ts";
import { mockReview, reviewId } from "./chat-action-fixture.ts";
import {
  approval,
  chatWithActions,
  actionLink,
  installApproval,
} from "./approval-story.ts";
import {
  catalogConnector,
  noAuthMethod,
} from "./chat-capability-connector-test-helpers.ts";

const context = testContext();

test("a public connector in chat only continues on the server receipt", async () => {
  const request = approval(
    {
      actionType: "connector.connect",
      arguments: { connectorSlug: "public-data" },
    },
    { title: "Connect public data", actions: [] },
  );
  const { writes } = installApproval(context, request);
  await chatWithActions(context, "[Open connector](" + actionLink + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  await card.findByText("Connect public data");
  const open = await card.findByText("Review", { selector: "a" });
  expect(open).toHaveAttribute("href", actionLink);
  expect(open).toHaveAttribute("target", "_blank");
  expect(open).toHaveAttribute("rel", "noopener noreferrer");
  expect(card.queryByText(/Task queued/u)).toBeNull();
  // Leave the new document to the browser instead of fetching it in Happy DOM.
  document.addEventListener(
    "click",
    (event) => {
      expect(event.defaultPrevented).toBeFalsy();
      event.preventDefault();
    },
    { once: true, signal: context.signal },
  );
  click(open);
  mockReview(context, request.request, reviewId, {
    ...request,
    status: "completed",
    continued: true,
  });
  window.dispatchEvent(new Event("focus"));
  await card.findByText(/Completed · Task queued/u);
  expect(writes).toStrictEqual([]);
});

test("chat-capability-connectors-013 Public data requires an explicit grant bound to the requested action", async () => {
  const definition = catalogConnector({
    slug: "public-data",
    label: "Public data",
    method: noAuthMethod(),
  });
  const target = { kind: "builtin", connectorSlug: definition.slug } as const;
  const account = connectorAccountFixture(target, { authMethod: "public" });
  const requested = context.mocks.deferred<void>();
  const allow = context.mocks.deferred<void>();
  let enabled = false;
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: definition });
  });
  mockAccountDirectory(context, () => {
    return enabled ? [account] : [];
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return enabled && account.id === params.connectionId
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Missing account" },
          });
    },
  );
  context.mocks.api(
    builtinConnectorNoAuthGrantContract.connect,
    async ({ params, body, request, respond }) => {
      expect(request.headers.get("X-Okou-Chat-Action")).toBe(reviewId);
      if (
        params.connectorSlug !== definition.slug ||
        body.authMethod !== "public"
      ) {
        return respond(400, {
          error: { code: "BAD_REQUEST", message: "Wrong connector or grant" },
        });
      }
      requested.resolve();
      await allow.promise;
      enabled = true;
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: definition.slug,
      });
      return respond(200, { connectionId: account.id });
    },
  );
  const path = mockReview(
    context,
    {
      actionType: "connector.connect",
      arguments: { connectorSlug: definition.slug },
    },
    reviewId,
    { threadId: RUN_THREAD_ID },
  );
  await setupPage({ context, host: "app.okou.ai", path });
  try {
    const connect = await findFastControl("button", "Connect");
    expect(requested.settled()).toBeFalsy();
    click(connect);
    await requested.promise;
    expect(screen.queryByText("Public data connected")).toBeNull();
    expect(enabled).toBeFalsy();
    allow.resolve();
    await screen.findByText("Public data connected");
    expect(enabled).toBeTruthy();
  } finally {
    if (!allow.settled()) {
      allow.resolve();
    }
  }
});

test("chat-capability-connectors-011 opening Canonical Drive with a healthy default cannot submit a reconnect", async () => {
  const drive = catalogConnector({
    slug: "canonical-drive",
    label: "Canonical Drive",
    method: noAuthMethod(),
  });
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: drive.slug },
    { authMethod: "public", displayName: "Archive desk" },
  );
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: drive });
  });
  context.mocks.api(
    connectorAccountsContract.connections,
    ({ query, respond }) => {
      const match =
        query.kind === "builtin" && query.connectorSlug === drive.slug;
      return respond(200, {
        connections: match ? [account] : [],
        defaultConnection: match ? account : null,
        nextCursor: null,
      });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return params.connectionId === account.id
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown account" },
          });
    },
  );
  const grants: string[] = [];
  context.mocks.api(
    builtinConnectorNoAuthGrantContract.connect,
    ({ params, respond }) => {
      grants.push(params.connectorSlug);
      return respond(200, { connectionId: account.id });
    },
  );
  const path = mockReview(
    context,
    {
      actionType: "connector.connect",
      arguments: { connectorSlug: drive.slug, connectionId: account.id },
    },
    reviewId,
    { threadId: RUN_THREAD_ID },
  );
  await setupPage({ context, host: "app.okou.ai", path });
  await findFastControl("button", "Reconnect");
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(grants).toStrictEqual([]);
});
