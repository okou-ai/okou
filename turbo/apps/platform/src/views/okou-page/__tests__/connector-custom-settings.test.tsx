import { mockReview } from "./chat-action-fixture.ts";
import {
  customConnectorByIdContract,
  customConnectorsContract,
  type UpdateCustomConnectorBody,
  customConnectorOAuth2Contract,
  customConnectorValuesContract,
  type CustomConnectorHttpResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import {
  click,
  fill,
  setupPage,
  startPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  captureAuthorizationTabs,
  customConnector,
  mcpCustomConnector,
  mockSavedConnectorAccounts,
  getConnectorCard,
  mockCustomConnectorStory,
  customConnectorAccount,
  chooseConnectorAuthentication,
  mockPublicConnectorStatus,
  publicStatusItem,
  mockOAuthCompletions,
} from "./connector-page-test-helpers.ts";
import { findButton } from "./chat-run-test-fixtures.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { findAction } from "./connector-integrations-test-helpers.ts";

const context = testContext();

const path = "/connectors?scope=custom";

function connectionRequest(connectorSlug: string, connectionId?: string) {
  return mockReview(context, {
    actionType: "connector.connect",
    arguments: { connectorSlug, ...(connectionId ? { connectionId } : {}) },
  });
}

test("connectors-custom-003 switching HTTP authentication preserves its draft before creating a public connector", async () => {
  mockCustomConnectorStory(context);
  await setupPage({ context, path });
  click(await findFastControl("button", "New custom connector"));
  const form = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  await fill(within(form).getByPlaceholderText("Acme API"), "Guest data");
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://public.example.test/",
  );
  await chooseConnectorAuthentication(form, "API authentication");
  const header = within(form).getByPlaceholderText("Authorization");
  await fill(header, "X-Public-Key");
  click(within(form).getByRole("combobox", { name: "Authentication" }));
  expect(
    screen.queryByRole("option", { name: "Automatic" }),
  ).not.toBeInTheDocument();
  click(await screen.findByRole("option", { name: "No authentication" }));
  expect(
    within(form).queryByPlaceholderText("Authorization"),
  ).not.toBeInTheDocument();
  await chooseConnectorAuthentication(form, "API authentication");
  expect(within(form).getByPlaceholderText("Authorization")).toHaveValue(
    "X-Public-Key",
  );
  await chooseConnectorAuthentication(form, "No authentication");
  const create = await findFastControl("button", "Create", form);
  expect(create).toBeEnabled();
  click(create);
  await screen.findByText("Guest data");
});

test("edits made during creation continue on the saved connector without creating it twice", async () => {
  const first = customConnector({
    displayName: "Guest data",
    authMode: "none",
    fields: [],
    headerInjections: [],
    queryInjections: [],
  });
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const updated = context.mocks.deferred<{
    id: string;
    body: UpdateCustomConnectorBody;
  }>();
  mockCustomConnectorStory(context);
  context.mocks.api(
    customConnectorsContract.create,
    async ({ withSignal, respond }) => {
      started.resolve();
      await withSignal(release.promise);
      return respond(201, first);
    },
  );
  context.mocks.api(
    customConnectorByIdContract.update,
    ({ params, body, respond }) => {
      updated.resolve({ id: params.id, body });
      return respond(200, { ...first, displayName: "Revised name" });
    },
  );
  await setupPage({ context, path });
  click(await findFastControl("button", "New custom connector"));
  const form = await screen.findByRole("dialog");
  const name = within(form).getByPlaceholderText("Acme API");
  await fill(name, first.displayName);
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://api.acme.test/v1/",
  );
  await chooseConnectorAuthentication(form, "No authentication");
  click(await findFastControl("button", "Create", form));
  await started.promise;
  await fill(name, "Revised name");
  release.resolve();
  const save = await findFastControl("button", "Save");
  expect(screen.getByPlaceholderText("Acme API")).toHaveValue("Revised name");
  click(save);
  await expect(updated.promise).resolves.toMatchObject({
    id: first.id,
    body: { displayName: "Revised name" },
  });
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });
});

test("connectors-custom-011 renaming the connected API preserves its prefix until deletion", async () => {
  const api = customConnector({ displayName: "Acme API" });
  mockCustomConnectorStory(context, [
    { connector: api, account: customConnectorAccount(api.id) },
  ]);
  await setupPage({ context, path });
  await screen.findByText("Acme API");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const form = await screen.findByRole("dialog");
  await fill(within(form).getByPlaceholderText("Acme API"), "Acme Billing API");
  click(await findFastControl("button", "Save", form));
  await screen.findByText("Acme Billing API");
  const card = getConnectorCard("Acme Billing API");
  expect(card).toHaveTextContent("Manage accounts");
  expect(card).toHaveTextContent("https://api.acme.test/v1/");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Delete", { selector: '[role="menuitem"]' }));
  click(
    await findFastControl(
      "button",
      "Delete",
      await screen.findByRole("dialog"),
    ),
  );
  await screen.findByText(
    "Add an HTTP API or MCP server for your organization to use.",
  );
});
test("connectors-custom-021 saving an advanced multi-field definition retains its fields and injections", async () => {
  let update: { id: string; body: UpdateCustomConnectorBody } | undefined;
  const api = customConnector({
    fields: [
      { key: "api_key", label: "API Key", kind: "secret", required: true },
      { key: "tenant", label: "Tenant", kind: "variable", required: true },
    ],
    headerInjections: [
      { name: "X-Tenant", valueTemplate: "{{variables.tenant}}" },
    ],
    queryInjections: [
      { name: "api_key", valueTemplate: "{{secrets.api_key}}" },
    ],
  });
  mockCustomConnectorStory(context, [{ connector: api }]);
  context.mocks.api(
    customConnectorByIdContract.update,
    ({ params, body, respond }) => {
      update = { id: params.id, body };
      return respond(200, api);
    },
  );
  await setupPage({ context, path });
  await screen.findByText(api.displayName);
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const editor = await screen.findByRole("dialog");
  await within(editor).findByText(
    "Advanced API fields and injections are preserved when you save.",
  );
  click(await findFastControl("button", "Save", editor));
  await waitFor(() => {
    return expect(editor).not.toBeInTheDocument();
  });
  expect(update).toMatchObject({
    id: api.id,
    body: {
      prefixTemplates: api.prefixTemplates,
      fields: api.fields,
      headerInjections: api.headerInjections,
      queryInjections: api.queryInjections,
    },
  });
});

test("creating and editing manual MCP connectors supports multiple headers and query parameters", async () => {
  let createdBody: unknown;
  let updatedBody: UpdateCustomConnectorBody | undefined;
  const queryMcp = mcpCustomConnector({
    displayName: "Query MCP",
    fields: [
      {
        key: "secret",
        label: "API Token",
        kind: "secret",
        required: true,
        description: "Provider token",
      },
    ],
    headerInjections: [],
    queryInjections: [{ name: "api_key", valueTemplate: "{{secrets.secret}}" }],
  });
  let entries = [queryMcp];
  context.mocks.data.org({ id: "org_1", name: "Test Org", role: "admin" });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  mockSavedConnectorAccounts(context, () => {
    return [];
  });
  context.mocks.api(customConnectorsContract.create, ({ body, respond }) => {
    createdBody = body;
    const created = mcpCustomConnector({
      id: crypto.randomUUID(),
      slug: "_multi-mcp",
      displayName: body.displayName,
      headerInjections: body.headerInjections,
      queryInjections: body.queryInjections,
    });
    entries = [...entries, created];
    return respond(201, created);
  });
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    updatedBody = body;
    const updated = {
      ...queryMcp,
      headerInjections: body.headerInjections,
      queryInjections: body.queryInjections,
    };
    entries = [updated];
    return respond(200, updated);
  });
  await setupPage({ context, path });

  // Editing an existing single-secret query connector exposes its query row and preserves its field metadata.
  await screen.findByText("Query MCP");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const editor = await screen.findByRole("dialog");
  expect(within(editor).getByPlaceholderText("api_key")).toHaveValue("api_key");
  click(
    await findFastControl("button", "Add header or query parameter", editor),
  );
  await fill(within(editor).getByPlaceholderText("Authorization"), "X-Region");
  await fill(
    within(editor).getByPlaceholderText("Bearer {{secret}}"),
    "us-east",
  );
  click(await findFastControl("button", "Save", editor));
  await waitFor(() => {
    return expect(editor).not.toBeInTheDocument();
  });
  expect(updatedBody).toMatchObject({
    fields: queryMcp.fields,
    headerInjections: [{ name: "X-Region", valueTemplate: "us-east" }],
    queryInjections: [{ name: "api_key", valueTemplate: "{{secrets.secret}}" }],
  });

  click(await findFastControl("button", "New custom connector"));
  const form = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  click(within(form).getByRole("combobox", { name: "Connector type" }));
  click(await screen.findByRole("option", { name: "MCP · Streamable HTTP" }));
  await fill(within(form).getByPlaceholderText("Acme API"), "Multi Auth MCP");
  await fill(
    within(form).getByPlaceholderText("https://mcp.acme.com/server"),
    "https://mcp.multi.example.test/mcp",
  );
  await chooseConnectorAuthentication(form, "API authentication");
  click(within(form).getByRole("combobox", { name: "Location 1" }));
  click(await screen.findByRole("option", { name: "Query parameter" }));
  expect(within(form).getByPlaceholderText("api_key")).toHaveValue("api_key");
  expect(within(form).getByPlaceholderText("{{secret}}")).toHaveValue(
    "{{secret}}",
  );

  click(await findFastControl("button", "Add header or query parameter", form));
  await fill(within(form).getByPlaceholderText("Authorization"), "X-Tenant");
  await fill(
    within(form).getByPlaceholderText("Bearer {{secret}}"),
    "acme-prod",
  );

  click(await findFastControl("button", "Add header or query parameter", form));
  const headerNameInputs =
    within(form).getAllByPlaceholderText("Authorization");
  const headerTemplateInputs =
    within(form).getAllByPlaceholderText("Bearer {{secret}}");
  await fill(headerNameInputs[1]!, "x-tenant");
  await fill(headerTemplateInputs[1]!, "duplicate");
  await within(form).findByText(
    "Each header name and query parameter name must be unique.",
  );
  const createButton = await findFastControl("button", "Create", form);
  expect(createButton).toBeDisabled();

  const removeButtons = queryAllByRoleFast("button", form).filter((button) => {
    return button.getAttribute("aria-label") === "Remove parameter";
  });
  click(removeButtons[2]!);
  expect(createButton).toBeEnabled();
  click(createButton);
  await waitFor(() => {
    return expect(form).not.toBeInTheDocument();
  });
  expect(createdBody).toMatchObject({
    kind: "mcp",
    displayName: "Multi Auth MCP",
    endpoint: "https://mcp.multi.example.test/mcp",
    authMode: "manual",
    headerInjections: [{ name: "X-Tenant", valueTemplate: "acme-prod" }],
    queryInjections: [{ name: "api_key", valueTemplate: "{{secrets.secret}}" }],
  });
});

test("connecting a manual custom connector preserves internal spaces and supports Basic Auth encoding", async () => {
  const spaceConnector = mcpCustomConnector({
    displayName: "Header Space MCP",
    headerInjections: [
      { name: "Authorization", valueTemplate: "{{secrets.secret}}" },
    ],
  });
  const basicConnector = mcpCustomConnector({
    id: crypto.randomUUID(),
    slug: "_basic-mcp",
    displayName: "Basic Auth MCP",
    headerInjections: [
      { name: "Authorization", valueTemplate: "Basic {{secrets.secret}}" },
    ],
  });
  context.mocks.data.org({ id: "org_1", name: "Test Org", role: "admin" });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [spaceConnector, basicConnector] });
  });
  mockSavedConnectorAccounts(context, () => {
    return [...createdAccounts.values()];
  });
  const submitted = new Map<string, unknown>();
  const createdAccounts = new Map<
    string,
    ReturnType<typeof customConnectorAccount>
  >();
  context.mocks.api(
    customConnectorValuesContract.set,
    ({ params, body, respond }) => {
      submitted.set(params.id, body.values);
      const target =
        params.id === spaceConnector.id ? spaceConnector : basicConnector;
      const account = customConnectorAccount(target.id);
      createdAccounts.set(account.id, account);
      return respond(200, {
        ...target,
        connectionId: account.id,
      });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      const account = createdAccounts.get(params.connectionId);
      return account
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown account" },
          });
    },
  );
  await setupPage({ context, path });

  const spaceCard = getConnectorCard("Header Space MCP");
  click(await findFastControl("button", "Connect Header Space MCP", spaceCard));
  const spaceDialog = await screen.findByRole("dialog", {
    name: "Connect Header Space MCP",
  });
  expect(
    within(spaceDialog).queryByText("Encode username and password"),
  ).not.toBeInTheDocument();
  await fill(
    within(spaceDialog).getByLabelText("Secret"),
    "  Bearer tok-with-space 123  ",
  );
  click(await findFastControl("button", "Save", spaceDialog));
  await waitFor(() => {
    return expect(submitted.has(spaceConnector.id)).toBeTruthy();
  });
  expect(submitted.get(spaceConnector.id)).toStrictEqual([
    { key: "secret", kind: "secret", value: "Bearer tok-with-space 123" },
  ]);

  const namingDialog = await screen.findByRole("dialog", {
    name: "Name your Header Space MCP account",
  });
  click(await findFastControl("button", "Skip", namingDialog));
  await waitFor(() => {
    return expect(namingDialog).not.toBeInTheDocument();
  });

  const basicCard = getConnectorCard("Basic Auth MCP");
  click(await findFastControl("button", "Connect Basic Auth MCP", basicCard));
  const basicDialog = await screen.findByRole("dialog", {
    name: "Connect Basic Auth MCP",
  });
  click(within(basicDialog).getByText("Encode username and password"));
  const usernameInput = within(basicDialog).getByLabelText("Username");
  const passwordInput = within(basicDialog).getByLabelText("Password");
  const saveButton = await findFastControl("button", "Save", basicDialog);

  await fill(usernameInput, "bad:user");
  await fill(passwordInput, "p@ss:word");
  await within(basicDialog).findByText("Username cannot contain a colon (:).");
  expect(saveButton).toBeDisabled();

  // Direct secret edits clear the Basic Auth helper draft and re-enable Save.
  await fill(within(basicDialog).getByLabelText("Secret"), "cHJlLWVuY29kZWQ=");
  expect(
    within(basicDialog).queryByText("Username cannot contain a colon (:)."),
  ).not.toBeInTheDocument();
  expect(saveButton).toBeEnabled();

  await fill(usernameInput, "alice");
  await fill(passwordInput, "p@ss:word 1");
  expect(
    within(basicDialog).queryByText("Username cannot contain a colon (:)."),
  ).not.toBeInTheDocument();
  expect(saveButton).toBeEnabled();
  click(saveButton);
  await waitFor(() => {
    return expect(submitted.has(basicConnector.id)).toBeTruthy();
  });
  expect(submitted.get(basicConnector.id)).toStrictEqual([
    {
      key: "secret",
      kind: "secret",
      value: btoa("alice:p@ss:word 1"),
    },
  ]);
});
test("connectors-custom-024 the unconnected API separates card activation from definition actions", async () => {
  const api = customConnector();
  mockCustomConnectorStory(context, [{ connector: api }]);
  await setupPage({ context, path });
  await screen.findByText(api.displayName);
  const card = getConnectorCard(api.displayName);
  expect(card).toHaveTextContent("HTTP API");
  expect(card).toHaveTextContent("No accounts");
  expect(card).toHaveTextContent(api.prefixTemplates[0]!);
  await expect(
    findFastControl("button", "Connect Acme Search", card),
  ).resolves.toBeEnabled();
  expect(
    within(card).queryByLabelText("Manage Acme Search access"),
  ).not.toBeInTheDocument();
  click(await findFastControl("button", "More options"));
  const menu = await screen.findByRole("menu");
  expect(within(menu).getByText("Edit")).toBeInTheDocument();
  expect(within(menu).getByText("Delete")).toBeInTheDocument();
  expect(within(menu).queryByText("Connect")).not.toBeInTheDocument();
});

test("connectors-custom-017 connected filters retain a service whose nondefault OAuth accounts are healthy", async () => {
  const configured = mcpCustomConnector();
  const empty = mcpCustomConnector({
    id: crypto.randomUUID(),
    slug: "_empty",
    displayName: "Empty MCP",
  });
  const primary = customConnectorAccount(configured.id, {
    authMethod: "oauth",
    displayName: "Original default",
    connectionStatus: "reconnect-required",
    reconnectReason: "authorization_expired_or_revoked",
  });
  context.mocks.data.org({ id: "org_1", name: "Test Org", role: "admin" });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [configured, empty] });
  });
  const accounts = [
    primary,
    ...["Work", "Personal"].map((displayName) => {
      return customConnectorAccount(configured.id, {
        authMethod: "oauth",
        displayName,
        isDefault: false,
      });
    }),
  ];
  mockSavedConnectorAccounts(context, () => {
    return accounts;
  });
  await setupPage({ context, path });
  await screen.findByText("Empty MCP");
  const unused = getConnectorCard("Empty MCP");
  expect(unused).toHaveTextContent("No accounts");
  await expect(
    findFastControl("button", "Connect Empty MCP", unused),
  ).resolves.toBeEnabled();
  expect(getConnectorCard("Acme MCP")).toHaveTextContent("Manage accounts");
  click(await findFastControl("radio", /^Connected/));
  await waitFor(() => {
    return expect(screen.queryByText("Empty MCP")).toBeNull();
  });
  const service = getConnectorCard("Acme MCP");
  click(await findFastControl("button", /manage.*accounts/i, service));
  const dialog = within(await screen.findByRole("dialog"));
  const row = await dialog.findByRole("group", { name: "Original default" });
  expect(row).toHaveTextContent(/default/i);
  await expect(
    findFastControl("button", "Reconnect", row),
  ).resolves.toBeEnabled();
  for (const name of ["Work", "Personal"]) {
    expect(dialog.getByText(name)).toBeInTheDocument();
  }
});

async function selectScope(label: string) {
  const radio = await screen.findByText(label, { selector: '[role="radio"]' });
  click(radio);
}
function reports() {
  const connector = customConnector({ displayName: "Acme Reports" });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
}
test("connectors-directory-custom-004 a member can inspect the empty Custom scope", async () => {
  context.mocks.data.org({ role: "member" });
  await setupPage({ context, path: "/connectors" });
  await findButton("Connect GitHub");
  await selectScope("Custom");
  await screen.findByText(
    "Add an HTTP API or MCP server for your organization to use.",
  );
  expect(screen.getByRole("heading", { name: "Custom" })).toBeInTheDocument();
  expect(new URL(window.location.href).searchParams.get("scope")).toBe(
    "custom",
  );
  expect(screen.queryByText("GitHub")).not.toBeInTheDocument();
  await findButton("New custom connector");
});

test("connectors-directory-custom-008 failed custom search reports its service failure", async () => {
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(500, {
      error: { code: "UNAVAILABLE", message: "Catalog unavailable" },
    });
  });
  await setupPage({ context, path: "/connectors?keywords=recovered" });
  await screen.findByText("Couldn't load custom connectors.");
  expect(
    screen.queryByText('No connectors matching "recovered"'),
  ).not.toBeInTheDocument();
});

test("connectors-directory-custom-002 searching Acme groups both connectors by source", async () => {
  reports();
  mockPublicConnectorStatus(context, [
    publicStatusItem({ connectorSlug: "github", label: "Acme Reports" }),
  ]);
  await setupPage({ context, path: "/connectors" });
  const field = await screen.findByPlaceholderText("Find connectors");
  await fill(field, "acme");
  const built = await screen.findByText("Built-in connectors", {
    selector: "h2,h3",
  });
  const custom = await screen.findByText("Custom", { selector: "h2,h3" });
  for (const heading of [built, custom]) {
    const section = heading.closest("section")!;
    await expect(
      within(section).findByText("Acme Reports"),
    ).resolves.toBeInTheDocument();
  }
});
test("connectors-directory-custom-010 cancelling keeps the search and creating reveals the new service", async () => {
  mockCustomConnectorStory(context);
  await setupPage({
    context,
    path: "/connectors?scope=custom&keywords=missing",
  });
  const search = await screen.findByPlaceholderText("Find custom connectors");
  click(await findButton("New custom connector"));
  const cancelled = await screen.findByRole("dialog");
  click(await findButton("Cancel"));
  await waitFor(() => {
    return expect(cancelled).not.toBeInTheDocument();
  });
  expect(search).toHaveValue("missing");
  expect(new URL(location.href).searchParams.get("keywords")).toBe("missing");
  click(await findButton("New custom connector"));
  const form = await screen.findByRole("dialog");
  await fill(within(form).getByPlaceholderText("Acme API"), "Created Service");
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://created.example.test/",
  );
  await chooseConnectorAuthentication(form, "API authentication");
  click(await findButton("Create"));
  await screen.findByText("Created Service");
  expect(getConnectorCard("Created Service")).toHaveTextContent("No accounts");
  expect(new URL(location.href).searchParams.get("scope")).toBe("custom");
});

const customReconnectPath = "/connectors?scope=custom",
  label = "Harbor Records";
function records() {
  return customConnector({ slug: "_harbor-records", displayName: label });
}
function accountChanges() {
  const changed = new Map<string, unknown>();
  context.mocks.api(
    customConnectorValuesContract.set,
    ({ params, body, respond }) => {
      changed.set(params.id, body.account);
      return respond(400, {
        error: {
          code: "UNEXPECTED_CHANGE",
          message: "Unexpected account update",
        },
      });
    },
  );
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ params, body, respond }) => {
      changed.set(params.id, body.account);
      return respond(400, {
        error: {
          code: "UNEXPECTED_CHANGE",
          message: "Unexpected account authorization",
        },
      });
    },
  );
  return changed;
}
test("custom-default-reconnect-004 the inventory gates Connect until an empty account list settles", async () => {
  const connector = records();
  mockCustomConnectorStory(context, [{ connector }]);
  const changed = accountChanges(),
    gate = context.mocks.deferred<void>(),
    asked = context.mocks.deferred<void>();
  mockSavedConnectorAccounts(context, async () => {
    if (!asked.settled()) {
      asked.resolve();
    }
    await gate.promise;
    return [];
  });
  const app = await startPage({ context, path: customReconnectPath });
  await asked.promise;
  await screen.findByText(label);
  const before = queryFastControl("button", "Connect " + label);
  expect(before).toBeNull();
  gate.resolve();
  await app.ready;
  await screen.findByText(label);
  const card = getConnectorCard(label);
  const button = await findFastControl("button", "Connect " + label, card);
  expect(button).toBeEnabled();
  expect(card).toHaveTextContent(/no accounts|not connected|0 accounts/i);
  expect(changed.has(connector.id)).toBeFalsy();
});
test("custom-default-reconnect-003 replacing the default secret keeps the healthy sibling on its own account", async () => {
  const connector = records(),
    primary = customConnectorAccount(connector.id, {
      displayName: "Harbor Main",
    }),
    sibling = customConnectorAccount(connector.id, {
      displayName: "Harbor Archive",
      isDefault: false,
    });
  mockCustomConnectorStory(context, [{ connector, account: primary }]);
  mockSavedConnectorAccounts(context, () => {
    return [primary, sibling];
  });
  const saved = context.mocks.deferred<unknown>();
  context.mocks.api(customConnectorValuesContract.set, ({ body, respond }) => {
    saved.resolve(body);
    return respond(200, { ...connector, connectionId: primary.id });
  });
  await setupPage({
    context,
    path: connectionRequest(connector.slug),
  });
  click(await findFastControl("button", "Reconnect"));
  const dialog = await screen.findByRole("dialog");
  const secret = await within(dialog).findByLabelText("Secret", {
    exact: false,
  });
  await fill(secret, "local-replacement");
  click(await findFastControl("button", /save|connect/i, dialog));
  await expect(saved.promise).resolves.toMatchObject({
    account: { intent: "reconnect", connectionId: primary.id },
    values: [{ key: "secret", value: "local-replacement" }],
  });
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
});
test("an exact custom reconnect link keeps the manual form open after a sibling receipt", async () => {
  const connector = customConnector({ slug: "_acme-manual" });
  const selected = customConnectorAccount(connector.id, {
    displayName: "Work credentials",
    isDefault: false,
    connectionStatus: "reconnect-required",
  });
  const sibling = customConnectorAccount(connector.id);
  mockCustomConnectorStory(context, [{ connector, account: selected }]);
  mockSavedConnectorAccounts(context, () => {
    return [sibling, selected];
  });
  let receiptId = sibling.id;
  context.mocks.api(
    customConnectorValuesContract.set,
    ({ body, params, respond }) => {
      expect(params.id).toBe(connector.id);
      expect(body.account).toStrictEqual({
        intent: "reconnect",
        connectionId: selected.id,
      });
      if (receiptId === selected.id) {
        selected.connectionStatus = "connected";
      }
      return respond(200, { ...connector, connectionId: receiptId });
    },
  );
  await setupPage({
    context,
    path: connectionRequest("custom:" + connector.id, selected.id),
  });
  await screen.findByText("Work credentials");
  click(await findFastControl("button", "Reconnect"));
  const dialog = await screen.findByRole("dialog");
  await fill(
    within(dialog).getByLabelText("Secret", { exact: false }),
    "replacement",
  );
  click(await findFastControl("button", /save|connect/i, dialog));
  await within(dialog).findByText(
    /Connector account response identity mismatch/,
  );
  receiptId = selected.id;
  click(await findFastControl("button", /save|connect/i, dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
});

const provider = "https://provider.example.test/consent/local";
function providerSetup() {
  return customConnector({
    slug: "_harbor-records",
    displayName: label,
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "local-client",
      authorizationUrl: provider,
      tokenUrl: "https://provider.example.test/token",
      tokenEndpointAuthMethod: "client_secret_basic",
      pkceMethod: "S256",
      scopes: [],
      authorizationParams: {},
    },
  });
}
async function connect() {
  click(await findFastControl("button", "Connect"));
}
test("custom-default-reconnect-009 a saved account without a default explains why provider authorization cannot proceed", async () => {
  const definition = providerSetup(),
    orphan = customConnectorAccount(definition.id, {
      authMethod: "oauth",
      displayName: "Archive",
      isDefault: false,
    }),
    popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  mockCustomConnectorStory(context, [{ connector: definition }]);
  mockSavedConnectorAccounts(context, () => {
    return [orphan];
  });
  const changed = accountChanges();
  await setupPage({ context, path: connectionRequest("_harbor-records") });
  await expect(
    screen.findByText("Manage accounts", { selector: "a" }),
  ).resolves.toHaveAttribute("href", "/connectors");
  expect(queryFastControl("button", "Connect")).toBeNull();
  expect(popup.location.href).toBe("about:blank");
  expect(changed.has(definition.id)).toBeFalsy();
});

test("custom authorization remains retryable when neither window can be isolated", async () => {
  const connector = providerSetup();
  mockCustomConnectorStory(context, [{ connector }]);
  mockSavedConnectorAccounts(context, () => {
    return [];
  });
  context.mocks.api(customConnectorOAuth2Contract.start, ({ respond }) => {
    return respond(200, {
      result: "authorization",
      authorizationUrl: provider,
      oauthAttemptId: crypto.randomUUID(),
    });
  });
  const first = context.mocks.browser.authWindow();
  const second = context.mocks.browser.authWindow();
  for (const popup of [first, second]) {
    Object.defineProperty(popup, "opener", {
      set() {
        throw new DOMException("Cross-origin window", "SecurityError");
      },
    });
  }
  vi.spyOn(window, "open").mockReturnValueOnce(first).mockReturnValue(second);
  await setupPage({ context, path: connectionRequest("_harbor-records") });
  await connect();
  const dialog = await screen.findByRole("dialog", {
    name: "Continue connecting Harbor Records",
  });
  expect(first.closed).toBeTruthy();
  click(await findFastControl("button", "Open Harbor Records", dialog));
  await expect(
    screen.findByText(/allow pop-ups for this site/i),
  ).resolves.toBeInTheDocument();
  expect(second.closed).toBeTruthy();
  expect(second.location.href).toBe("about:blank");
  await expect(findFastControl("button", "Connect")).resolves.toBeEnabled();
});

test("custom-default-reconnect-006 closing the provider tab after a blocked popup releases the first-account consent action", async () => {
  const service = providerSetup();
  mockCustomConnectorStory(context, [{ connector: service }]);
  mockSavedConnectorAccounts(context, () => {
    return [];
  });
  mockOAuthCompletions(context);
  context.mocks.http.get(provider, () => {
    return new Response("<title>Provider consent</title>", {
      headers: { "Content-Type": "text/html" },
    });
  });
  const intent = context.mocks.deferred<unknown>();
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ body, respond }) => {
      intent.resolve(body.account);
      return respond(200, {
        result: "authorization",
        authorizationUrl: provider,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage({ context, path: connectionRequest("_harbor-records") });
  const pages = captureAuthorizationTabs();
  vi.spyOn(window, "open").mockReturnValueOnce(null);
  await connect();
  const dialog = await screen.findByRole("dialog", {
    name: "Continue connecting Harbor Records",
  });
  click(await findFastControl("button", "Open Harbor Records", dialog));
  await waitFor(() => {
    return expect(intent.settled()).toBeTruthy();
  });
  await expect(intent.promise).resolves.toMatchObject({ intent: "add" });
  const tab = pages.mock.results.at(-1)?.value;
  if (!tab) {
    throw new Error("Authorization did not open a browser tab");
  }
  try {
    await waitFor(() => {
      return expect(tab.url).toBe(provider);
    });
    await waitFor(() => {
      return expect(
        screen.getByText(/connecting/i, { selector: "button" }),
      ).toBeDisabled();
    });
  } finally {
    await tab.close();
  }
  await expect(findFastControl("button", "Connect")).resolves.toBeEnabled();
});

test("Desktop confirms a custom connector in the system browser and reloads the approved account", async () => {
  const connector = providerSetup();
  const account = customConnectorAccount(connector.id, { authMethod: "oauth" });
  const attemptId = crypto.randomUUID();
  const ticket = "x".repeat(43);
  const open = vi
    .fn<(id: string, url: string) => Promise<string>>()
    .mockResolvedValue(ticket);
  desktop(undefined, undefined, {
    open,
    cancel: vi.fn<(id: string) => void>(),
  });
  const popup = context.mocks.browser.open(null);
  const completions = mockOAuthCompletions(context);
  mockCustomConnectorStory(context, [{ connector }]);
  mockSavedConnectorAccounts(context, () => {
    return completions.has(attemptId) ? [account] : [];
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(account.id);
      return respond(200, account);
    },
  );
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ request, params, respond }) => {
      expect(params.id).toBe(connector.id);
      expect(request.headers.get("X-Okou-Connector-Return")).toBe("desktop");
      return respond(200, {
        result: "authorization",
        oauthAttemptId: attemptId,
        authorizationUrl: provider,
      });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, respond }) => {
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      completions.set(attemptId, account.id);
      return respond(200, {
        status: "success",
        username: "tester",
        customConnectorId: connector.id,
      });
    },
  );
  await setupPage({ context, path: connectionRequest("_harbor-records") });
  await connect();
  await screen.findByText("Harbor Records connected");
  expect(open).toHaveBeenCalledWith(attemptId, provider);
  expect(popup.calls).toStrictEqual([]);
});

test("A directed Acme sign-in opens provider consent directly and links the approved account", async () => {
  const authorizationUrl = "https://acme.example.test/consent/workspace";
  const connector = providerSetup();
  Object.assign(connector, {
    slug: "_acme-consent",
    displayName: "Acme OAuth",
    oauthConfig: { ...connector.oauthConfig, authorizationUrl },
  });
  const account = customConnectorAccount(connector.id, {
    authMethod: "oauth",
    displayName: "Workspace Acme account",
  });
  const attemptId = crypto.randomUUID();
  let accepted = false;
  mockCustomConnectorStory(context, [{ connector }]);
  mockSavedConnectorAccounts(context, () => {
    return accepted ? [account] : [];
  });
  const completions = mockOAuthCompletions(context);
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(account.id);
      return respond(200, account);
    },
  );
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ params, body, respond }) => {
      expect(params.id).toBe(connector.id);
      expect(body.account).toMatchObject({ intent: "add" });
      return respond(200, {
        result: "authorization",
        oauthAttemptId: attemptId,
        authorizationUrl,
      });
    },
  );
  context.mocks.http.get(authorizationUrl, () => {
    return new Response("<title>Acme consent</title>", {
      headers: { "content-type": "text/html" },
    });
  });
  await setupPage({
    context,
    path: connectionRequest("_acme-consent"),
  });
  const pages = captureAuthorizationTabs();
  await connect();
  const child = await waitFor(() => {
    const entry = pages.mock.results.find((result) => {
      return result.value.url === authorizationUrl;
    });
    if (!entry) {
      throw new Error("Waiting for Acme consent in the authorization tab");
    }
    return entry.value;
  });
  try {
    accepted = true;
    completions.set(attemptId, account.id);
    await child.close();
    await screen.findByText("Acme OAuth connected");
    expect(screen.queryByRole("dialog")).toBeNull();
  } finally {
    if (!child.closed) {
      await child.close();
    }
  }
});

test.each([
  ["custom-default-reconnect-007", "deliver"],
  ["Withheld control", "withhold"],
] as const)(
  "%s %s the pending default-account lookup after leaving the connection page",
  async (_label, mode) => {
    const service = providerSetup();
    mockCustomConnectorStory(context, [{ connector: service }]);
    const lookup = context.mocks.deferred<void>();
    const finish = context.mocks.deferred<void>();
    const delivered = context.mocks.deferred<void>();
    let saving = false;
    mockSavedConnectorAccounts(context, () => {
      return [];
    });
    const decode = Response.prototype.json;
    vi.spyOn(Response.prototype, "json").mockImplementation(async function (
      this: Response,
    ) {
      const payload: unknown = await decode.call(this);
      if (
        saving &&
        new URL(this.url).pathname ===
          connectorAccountsContract.connections.path &&
        !lookup.settled()
      ) {
        lookup.resolve();
        await finish.promise;
        delivered.resolve();
      }
      return payload;
    });
    const changed = accountChanges();
    await setupPage({ context, path: connectionRequest("_harbor-records") });
    const tabs = captureAuthorizationTabs();
    saving = true;
    await connect();
    await lookup.promise;
    const opened = tabs.mock.results.at(-1)?.value;
    expect(opened?.url).toBe("about:blank");
    const back = queryAllByRoleFast("link").find((link) => {
      return link.getAttribute("href") === "/connectors";
    });
    if (!back) {
      throw new Error("Missing connector directory link");
    }
    expect(back).toHaveAttribute("target", "_blank");
    expect(back).toHaveAttribute("rel", "noopener noreferrer");
    // The directory link keeps this tab open. A history change leaves it.
    window.history.pushState(null, "", "/connectors");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      return expect(opened?.closed).toBeTruthy();
    });
    if (mode === "deliver") {
      finish.resolve();
      await delivered.promise;
    }
    expect(delivered.settled()).toBe(mode === "deliver");
    expect(location.pathname).toBe("/connectors");
    expect(changed.has(service.id)).toBeFalsy();
  },
);

const MANAGED_CONNECTION_ID = "f7000000-0000-4000-a000-000000000a41";
const ACCOUNT_LIST_ERROR = "Ordinary connector accounts are unavailable";
const ACCOUNT_LOOKUP_ERROR = "Connector account not found";

function managedWorkspace(
  updatedAt: string | null,
): CustomConnectorHttpResponse {
  return customConnector({
    id: "f7000000-0000-4000-a000-000000000a40",
    slug: "_managed-workspace",
    displayName: "Managed workspace",
    prefixTemplates: ["https://open.feishu.cn/open-apis/"],
    fields: [],
    headerInjections: [],
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "feishu",
      clientId: "cli_managed_workspace",
      authorizationUrl:
        "https://accounts.feishu.cn/open-apis/authen/v1/authorize",
      tokenUrl: "https://open.feishu.cn/open-apis/authen/v2/oauth/token",
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: [],
      authorizationParams: {},
    },
    ...(updatedAt === null
      ? { connected: false, missingRequiredFields: ["oauth"] }
      : {
          connected: true,
          connectedAccountId: MANAGED_CONNECTION_ID,
          connectedAccountUpdatedAt: updatedAt,
          missingRequiredFields: [],
        }),
    configuredFieldKeys: [],
  });
}

test("Connected counts only connectors with a visible directory card", async () => {
  const managed = managedWorkspace("2026-03-01T00:00:00.000Z");
  const visible = customConnector({ slug: "_feishu-reports" });
  const connectors = [managed, visible];
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors });
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(
        200,
        connectors.map(({ id, displayName }) => {
          return {
            target: { kind: "custom" as const, customConnectorId: id },
            label: displayName,
            integrationManaged: id === managed.id,
            icon: null,
            hasPermissions: false,
            accounts: [],
          };
        }),
      );
    },
  );
  await setupPage({ context, path: "/connectors?scope=connected" });
  await screen.findByText(visible.displayName);
  expect(screen.getByTestId("connectors-scope-connected")).toHaveTextContent(
    /^Connected\s*1$/u,
  );
  expect(screen.getByTestId("connectors-scope-custom")).toHaveTextContent(
    /^Custom\s*1$/u,
  );
  expect(screen.queryByText(managed.displayName)).toBeNull();
});

test("Preserve the feishu managed default connection lifecycle", async () => {
  const server = { connector: managedWorkspace("2026-03-01T00:00:00.000Z") };
  const reconnectIntent = context.mocks.deferred<unknown>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [server.connector] });
  });
  context.mocks.api(connectorAccountsContract.connections, ({ respond }) => {
    return respond(403, {
      error: { code: "FORBIDDEN", message: ACCOUNT_LIST_ERROR },
    });
  });
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: ACCOUNT_LOOKUP_ERROR },
    });
  });
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ params, body, respond }) => {
      expect(params.id).toBe(server.connector.id);
      reconnectIntent.resolve(body.account);
      // The integration already holds the workspace grant, so the provider
      // refreshes the same managed account without a consent page.
      server.connector = managedWorkspace("2026-03-02T00:00:00.000Z");
      return respond(200, {
        result: "connected",
        connector: server.connector,
        connectionId: MANAGED_CONNECTION_ID,
      });
    },
  );
  const authWindow = context.mocks.browser.authWindow();
  context.mocks.browser.open(authWindow);
  await setupPage({ context, path: connectionRequest("_managed-workspace") });
  await expect(
    screen.findByRole("heading", { name: "Managed workspace connected" }),
  ).resolves.toBeInTheDocument();

  click(await findAction("button", "Reconnect"));

  await expect(reconnectIntent.promise).resolves.toStrictEqual({
    intent: "reconnect",
    connectionId: MANAGED_CONNECTION_ID,
  });
  await waitFor(() => {
    expect(authWindow.closed).toBeTruthy();
  });
  expect(
    screen.getByRole("heading", { name: "Managed workspace connected" }),
  ).toBeInTheDocument();
  expect(screen.queryByText(ACCOUNT_LIST_ERROR)).toBeNull();
  expect(screen.queryByText(ACCOUNT_LOOKUP_ERROR)).toBeNull();
  expect(screen.queryByRole("alert")).toBeNull();
});

test("An exact custom reconnect landing page reconnects a managed feishu connector", async () => {
  const connector = managedWorkspace(null);
  const server = { connector };
  const account = customConnectorAccount(connector.id, {
    id: MANAGED_CONNECTION_ID,
    authMethod: "oauth",
    externalUsername: "Ethan",
    connectionStatus: "reconnect-required",
    reconnectReason: "authorization_expired_or_revoked",
  });
  const attemptId = crypto.randomUUID();
  const completions = mockOAuthCompletions(context);
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [server.connector] });
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, query, respond }) => {
      expect(params.connectionId).toBe(MANAGED_CONNECTION_ID);
      expect(query).toMatchObject({
        kind: "custom",
        customConnectorId: connector.id,
      });
      return respond(200, account);
    },
  );
  const authUrl = "https://accounts.feishu.cn/open-apis/authen/v1/authorize";
  const reconnectIntent = context.mocks.deferred<unknown>();
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ params, body, respond }) => {
      expect(params.id).toBe(connector.id);
      reconnectIntent.resolve(body.account);
      return respond(200, {
        result: "authorization",
        oauthAttemptId: attemptId,
        authorizationUrl: authUrl,
      });
    },
  );
  const authWindow = context.mocks.browser.authWindow();
  const destination = { href: "about:blank" };
  Object.defineProperty(authWindow, "location", { value: destination });
  context.mocks.browser.open(authWindow);

  await setupPage({
    context,
    path: connectionRequest("custom:" + connector.id, MANAGED_CONNECTION_ID),
  });
  await expect(
    screen.findByRole("heading", { name: "Managed workspace" }),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Ethan")).toBeInTheDocument();

  const reconnect = await findAction("button", "Reconnect");
  reconnect.focus();
  await userEvent.keyboard("{Enter}");
  await expect(reconnectIntent.promise).resolves.toStrictEqual({
    intent: "reconnect",
    connectionId: MANAGED_CONNECTION_ID,
  });
  await waitFor(() => {
    expect(destination.href).toBe(authUrl);
  });

  await expect(findAction("button", "Reconnecting...")).resolves.toBeDisabled();

  server.connector = managedWorkspace("2026-03-02T00:00:00.000Z");
  account.connectionStatus = "connected";
  account.reconnectReason = null;
  completions.set(attemptId, MANAGED_CONNECTION_ID);
  authWindow.close();

  await screen.findByRole("heading", { name: "Managed workspace connected" });
  expect(screen.queryByRole("alert")).toBeNull();
});

test("The custom account manager opens consent for the selected account directly", async () => {
  const connector = providerSetup();
  const account = customConnectorAccount(connector.id, {
    authMethod: "oauth",
    displayName: "Work account",
    isDefault: false,
    connectionStatus: "reconnect-required",
  });
  const primary = customConnectorAccount(connector.id, {
    authMethod: "oauth",
    displayName: "Personal account",
  });
  mockCustomConnectorStory(context, [{ connector, account: primary }]);
  mockSavedConnectorAccounts(context, () => {
    return [primary, account];
  });
  const popup = context.mocks.browser.authWindow();
  const destination = { href: "about:blank" };
  Object.defineProperty(popup, "location", { value: destination });
  context.mocks.browser.open(popup);
  mockOAuthCompletions(context);
  context.mocks.api(
    customConnectorOAuth2Contract.start,
    ({ body, respond }) => {
      expect(body.account).toStrictEqual({
        intent: "reconnect",
        connectionId: account.id,
      });
      return respond(200, {
        result: "authorization",
        authorizationUrl: provider,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage({ context, path });
  const card = await screen.findByText(connector.displayName);
  expect(card).toBeInTheDocument();
  click(
    await findFastControl(
      "button",
      /manage.*accounts/i,
      getConnectorCard(connector.displayName),
    ),
  );
  const manager = await screen.findByRole("dialog");
  const row = await within(manager).findByRole("group", {
    name: "Work account",
  });
  click(await findFastControl("button", "Reconnect", row));
  await waitFor(() => {
    expect(destination.href).toBe(provider);
  });
  expect(
    screen.queryByRole("dialog", { name: "Connect " + connector.displayName }),
  ).not.toBeInTheDocument();
  popup.close();
});

test.each(["http", "mcp"])(
  "A %s connector with no fields connects without an empty dialog",
  async (kind) => {
    const props = {
      authMode: "none" as const,
      fields: [],
      headerInjections: [],
      queryInjections: [],
      account: undefined,
    };
    const connector =
      kind === "http" ? customConnector(props) : mcpCustomConnector(props);
    const account = customConnectorAccount(connector.id);
    context.mocks.api(customConnectorsContract.list, ({ respond }) => {
      return respond(200, { connectors: [connector] });
    });
    const saved = context.mocks.deferred<unknown>();
    mockSavedConnectorAccounts(context, () => {
      return saved.settled() ? [account] : [];
    });
    context.mocks.api(
      customConnectorValuesContract.set,
      ({ body, respond }) => {
        saved.resolve(body);
        return respond(200, { ...connector, connectionId: account.id });
      },
    );
    await setupPage({ context, path });
    await screen.findByText(connector.displayName);
    click(
      await findFastControl(
        "button",
        "Connect " + connector.displayName,
        getConnectorCard(connector.displayName),
      ),
    );
    await expect(saved.promise).resolves.toStrictEqual({
      account: { intent: "add" },
      values: [],
    });
    expect(
      screen.queryByRole("dialog", {
        name: "Connect " + connector.displayName,
      }),
    ).toBeNull();
  },
);
