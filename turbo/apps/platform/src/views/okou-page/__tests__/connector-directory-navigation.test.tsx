import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { browserAuthMethod } from "./chat-capability-connector-test-helpers.ts";

import { fireEvent, screen, within, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findButton, queryButton } from "./chat-run-test-fixtures.ts";
import {
  mockConnectors,
  mockPublicConnectorStatus,
  publicStatusItem,
  getConnectorCard,
  customConnector,
} from "./connector-page-test-helpers.ts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { googleDriveCatalogItem } from "./chat-navigation-artifact-test-helpers.ts";

const context = testContext();

test("connectors-catalog-008 an incoming Axiom search can be replaced with GitHub and an empty result", async () => {
  await setupPage({ context, path: "/connectors?keywords=axiom" });
  const field = await screen.findByPlaceholderText("Find connectors");
  await findButton("Connect Axiom");
  expect(field).toHaveValue("axiom");
  expect(queryButton("Connect GitHub")).toBeNull();
  await fill(field, "github");
  await findButton("Connect GitHub");
  expect(queryButton("Connect Axiom")).toBeNull();
  expect(new URL(window.location.href).searchParams.get("keywords")).toBe(
    "github",
  );
  await fill(field, "missing-service");
  await expect(
    screen.findByText('No connectors matching "missing-service"'),
  ).resolves.toBeInTheDocument();
});

test("connectors-catalog-009 remote Slack search preserves the total size of the catalog", async () => {
  const git = publicStatusItem({ connectorSlug: "github", label: "GitHub" });
  const slack = publicStatusItem({ connectorSlug: "slack", label: "Slack" });
  context.mocks.api(
    connectorCatalogContract.discovery,
    ({ query, respond }) => {
      return respond(200, {
        connectors:
          query.keyword === "Slack" ? [slack] : query.keyword ? [] : [git],
        totalConnectorCount: 1234,
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  await findButton("Connect GitHub");
  const total = await screen.findByText(/Connect 1,234 services/);
  await fill(screen.getByPlaceholderText("Find connectors"), "Slack");
  await findButton("Connect Slack");
  expect(queryButton("Connect GitHub")).toBeNull();
  expect(total).toBeInTheDocument();
});

test("connectors-catalog-013 a revoked Gmail authorization remains a manageable connected account", async () => {
  mockConnectors(context, [
    {
      connectorSlug: "gmail",
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    },
  ]);
  await setupPage({ context, path: "/connectors" });
  await expect(findButton("Manage Gmail accounts")).resolves.toBeEnabled();
  const scope = queryAllByRoleFast("radio").find((item) => {
    return item.textContent === "Connected1";
  });
  expect(scope).toBeInTheDocument();
});

test("connectors-catalog-015 the Custom scope offers Acme Search and custom creation", async () => {
  mockConnectors(context, [{ connectorSlug: "github" }]);
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, {
      connectors: [customConnector({ displayName: "Acme Search" })],
    });
  });
  await setupPage({ context, path: "/connectors" });
  await findButton("Manage GitHub accounts");
  expect(screen.queryByText("Acme Search")).not.toBeInTheDocument();
  click(screen.getByText("Custom", { selector: '[role="radio"]' }));
  await screen.findByText("Acme Search");
  expect(queryButton("Filter connectors")).toBeNull();
  expect(screen.queryAllByTestId(/^connector-shelf-/)).toHaveLength(0);
  await expect(findButton("New custom connector")).resolves.toBeEnabled();
});

test("connectors-catalog-010 the unconnected GitHub catalog card launches its OAuth destination", async () => {
  const github = publicStatusItem({
    connectorSlug: "github",
    label: "GitHub",
    description: "Track pull requests in shared repositories.",
    authMethods: [browserAuthMethod()],
    singleAuthCodeAuthMethodId: "oauth",
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: github });
  });
  mockPublicConnectorStatus(context, [github]);
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  const destination = "https://github.example.test/connect/workspace";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ params, respond }) => {
      return respond(200, {
        authorizationUrl:
          params.connectorSlug === "github" ? destination : "about:blank",
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  const connect = await findButton("Connect GitHub");
  const card = getConnectorCard("GitHub");
  expect(card).toHaveTextContent(github.description!);
  expect(card).not.toHaveTextContent("No accounts");
  click(connect);
  await waitFor(() => {
    return expect(popup.location.href).toBe(destination);
  });
  popup.close();
});

test("connectors-category-filter-001 the open filter orders the whole catalog's positive categories and shows each total", async () => {
  const discovery = context.mocks.deferred<void>();
  context.mocks.api(connectorCatalogContract.discovery, async ({ respond }) => {
    await discovery.promise;
    return respond(200, {
      connectors: [
        {
          ...googleDriveCatalogItem("not-connected"),
          category: "docs-files-knowledge",
        },
      ],
      totalConnectorCount: 55,
      categoryConnectorCounts: {
        "meetings-scheduling": 0,
        "future-category": 3,
        "docs-files-knowledge": 40,
        "communication-collaboration": 12,
      },
    });
  });
  await setupPage({ context, host: "app.okou.ai", path: "/connectors" });
  const filters = await waitFor(() => {
    const button = queryAllByRoleFast("button").find((item) => {
      return item.getAttribute("aria-label") === "Filter connectors";
    });
    expect(button).toBeEnabled();
    return button!;
  });
  click(filters);
  const menu = await screen.findByRole("menu");
  discovery.resolve();
  await waitFor(() => {
    const options = queryAllByRoleFast("menuitemradio", menu);
    expect(
      options.map((option) => {
        return option.textContent?.trim();
      }),
    ).toStrictEqual([
      "All",
      "Communication12",
      "Documents40",
      "Future Category3",
    ]);
  });
});

test("connectors-category-virtualization-001 the open category reserves space for its unmounted services", async () => {
  const category = "communication-collaboration";
  const services = Array.from({ length: 48 }, (_, i) => {
    return publicStatusItem({
      connectorSlug: "service-" + i,
      label: "Messaging service " + i,
      category,
    });
  });
  mockPublicConnectorStatus(context, services, { [category]: services.length });
  await setupPage({ context, path: "/connectors?category=" + category });
  const grid = await screen.findByTestId("connector-category-grid");
  const mounted = within(grid).getAllByText(/^Messaging service \d+$/);
  expect(mounted.length).toBeGreaterThan(0);
  expect(mounted.length).toBeLessThan(services.length);
  const reserved = within(grid).getAllByTestId(
    "connector-category-reserved-rows",
  );
  expect(
    reserved.some((row) => {
      return /^span [1-9]\d*$/.test(row.style.gridRow);
    }),
  ).toBeTruthy();
});

test("connectors-catalog-debounce-001 rapid typing sends only the settled keyword and clearing cancels unsettled input", async () => {
  const git = publicStatusItem({ connectorSlug: "github", label: "GitHub" });
  const slack = publicStatusItem({ connectorSlug: "slack", label: "Slack" });
  const requestedKeywords: string[] = [];
  context.mocks.api(
    connectorCatalogContract.discovery,
    ({ query, respond }) => {
      if (query.keyword) {
        requestedKeywords.push(query.keyword);
      }
      return respond(200, {
        connectors:
          query.keyword === "slack" ? [slack] : query.keyword ? [] : [git],
        totalConnectorCount: 2,
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  await findButton("Connect GitHub");
  const field = screen.getByPlaceholderText("Find connectors");
  for (const value of ["s", "sl", "sla", "slac", "slack"]) {
    fireEvent.change(field, { target: { value } });
    expect(field).toHaveValue(value);
  }
  await findButton("Connect Slack");
  expect(requestedKeywords).toStrictEqual(["slack"]);

  fireEvent.change(field, { target: { value: "discarded" } });
  fireEvent.change(field, { target: { value: "" } });
  await findButton("Connect GitHub");
  expect(requestedKeywords).toStrictEqual(["slack"]);
});

test("reopening the same directory keyword after leaving mid-search reads the catalog again", async () => {
  await setupPage({ context, path: "/connectors" });
  const field = await screen.findByPlaceholderText("Find connectors");
  fireEvent.change(field, { target: { value: "github" } });
  window.history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await screen.findByLabelText("Message");
  window.history.pushState(null, "", "/connectors?keywords=github");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await expect(findButton("Connect GitHub")).resolves.toBeEnabled();
  expect(screen.getByPlaceholderText("Find connectors")).toHaveValue("github");
});

test("A failed account lookup leaves the connector catalog browsable", async () => {
  context.mocks.api(connectedConnectorsContract.list, ({ respond }) => {
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Accounts unavailable" },
    });
  });
  await setupPage({ context, path: "/connectors?keywords=github" });
  await screen.findByText("GitHub");
  await expect(
    within(getConnectorCard("GitHub")).findByText(
      "Accounts are unavailable for this connector.",
    ),
  ).resolves.toBeInTheDocument();
});
