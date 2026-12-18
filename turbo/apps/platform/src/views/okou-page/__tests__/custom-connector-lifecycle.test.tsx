import {
  customConnectorsContract,
  customConnectorByIdContract,
  customConnectorValuesContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  customConnector,
  chooseConnectorAuthentication,
  customConnectorAccount,
  getConnectorAction,
  mcpCustomConnector,
  mockCustomConnectorStory,
} from "./connector-page-test-helpers.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";

const context = testContext();

const path = "/connectors?scope=custom";

test("custom-connector-create-lifecycle-003 shows an invalid prefix inline and retries with the same draft", async () => {
  let entries: ReturnType<typeof customConnector>[] = [];
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(customConnectorsContract.create, ({ body, respond }) => {
    if (body.kind !== "mcp" && body.prefixTemplates[0] === "api.example.com") {
      return respond(400, {
        error: {
          code: "BAD_REQUEST",
          message:
            "Invalid prefix URL: api.example.com: URL must include a scheme",
        },
      });
    }
    const item = customConnector({ displayName: body.displayName });
    entries = [item];
    return respond(201, item);
  });
  await setupPage({ context, path });
  click(await findFastControl("button", "New custom connector"));
  const form = await screen.findByRole("dialog");
  const name = within(form).getByPlaceholderText("Acme API");
  const prefix = within(form).getByPlaceholderText("https://api.acme.com/v1/");
  await fill(name, "Draft API");
  await fill(prefix, "api.example.com");
  await chooseConnectorAuthentication(form, "API authentication");
  click(await findFastControl("button", "Create", form));
  await expect(within(form).findByRole("alert")).resolves.toHaveTextContent(
    "Enter a valid HTTPS URL",
  );
  expect(prefix).toHaveAccessibleDescription(/Enter a valid HTTPS URL/);
  expect(prefix).toHaveValue("api.example.com");
  expect(name).toHaveValue("Draft API");
  await fill(prefix, "https://api.example.com/");
  expect(within(form).queryByRole("alert")).not.toBeInTheDocument();
  click(await findFastControl("button", "Create", form));
  await screen.findByText("Draft API");
  expect(form).not.toBeInTheDocument();
});

test("custom-connector-create-lifecycle-001 a late create result updates the directory while preserving the new form", async () => {
  let entries: ReturnType<typeof customConnector>[] = [];
  const release = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(
    customConnectorsContract.create,
    async ({ body, respond }) => {
      received.resolve();
      await release.promise;
      const item = customConnector({
        displayName: body.displayName,
        prefixTemplates: body.kind === "mcp" ? [] : body.prefixTemplates,
      });
      entries = [item];
      return respond(201, item);
    },
  );
  await setupPage({ context, path });
  await screen.findByText(
    "Add an HTTP API or MCP server for your organization to use.",
  );
  click(await findFastControl("button", "New custom connector"));
  const form = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  await fill(within(form).getByPlaceholderText("Acme API"), "First API");
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "http://api.acme.test/v1/",
  );
  await chooseConnectorAuthentication(form, "API authentication");
  click(await findFastControl("button", "Create", form));
  await received.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  const search = await screen.findByPlaceholderText("Find custom connectors");
  await fill(search, "first");
  click(await findFastControl("button", "New custom connector"));
  const next = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  const field = within(next).getByPlaceholderText("Acme API");
  await fill(field, "Second API draft");
  release.resolve();
  await screen.findByText("First API");
  expect(next).toBeInTheDocument();
  expect(field).toHaveValue("Second API draft");
  expect(search).toHaveValue("first");
});

test("custom-connector-edit-lifecycle-004 keeps invalid edits in the current dialog only", async () => {
  mockCustomConnectorStory(context, [{ connector: customConnector() }]);
  context.mocks.api(customConnectorByIdContract.update, ({ respond }) => {
    return respond(400, {
      error: {
        code: "BAD_REQUEST",
        message:
          "Invalid prefix URL: api.example.com: URL must include a scheme",
      },
    });
  });
  await setupPage({ context, path });
  await screen.findByText("Acme Search");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const editor = await screen.findByRole("dialog");
  const prefix = within(editor).getByPlaceholderText(
    "https://api.acme.com/v1/",
  );
  await fill(prefix, "api.example.com");
  click(await findFastControl("button", "Save", editor));
  await expect(within(editor).findByRole("alert")).resolves.toHaveTextContent(
    "Enter a valid HTTPS URL",
  );
  expect(prefix).toHaveValue("api.example.com");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(editor).not.toBeInTheDocument();
  });
  click(await findFastControl("button", "New custom connector"));
  expect(
    within(await screen.findByRole("dialog")).queryByRole("alert"),
  ).not.toBeInTheDocument();
});

test("custom-connector-edit-lifecycle-002 a late edit result updates the directory while preserving the new form", async () => {
  const first = customConnector({ displayName: "First API" });
  let entries = [first];
  const release = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(
    customConnectorByIdContract.update,
    async ({ params, body, respond }) => {
      received.resolve();
      await release.promise;
      const item = customConnector({
        id: params.id,
        displayName: body.displayName,
        prefixTemplates: body.kind === "mcp" ? [] : body.prefixTemplates,
      });
      entries = [item];
      return respond(200, item);
    },
  );
  await setupPage({ context, path });
  await screen.findByText("First API");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const editor = await screen.findByRole("dialog");
  await fill(
    within(editor).getByPlaceholderText("Acme API"),
    "Saved first API",
  );
  await fill(
    within(editor).getByPlaceholderText("https://api.acme.com/v1/"),
    "http://api.acme.test/v1/",
  );
  click(await findFastControl("button", "Save", editor));
  await received.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  click(await findFastControl("button", "New custom connector"));
  const next = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  const field = within(next).getByPlaceholderText("Acme API");
  await fill(field, "Second API draft");
  release.resolve();
  await screen.findByText("Saved first API");
  expect(next).toBeInTheDocument();
  expect(field).toHaveValue("Second API draft");
});

const CONNECTION_ID = "e0000000-0000-4000-a000-000000000e51";

async function openConnect(): Promise<HTMLElement> {
  const connect = await waitFor(() => {
    return getConnectorAction("button", "Connect Acme Search");
  });
  click(connect);
  return await screen.findByRole("dialog", { name: "Connect Acme Search" });
}

test("Cancel a pending custom connection and connect another account", async () => {
  const connector = customConnector();
  mockCustomConnectorStory(context, [{ connector }]);
  const first = {
    started: context.mocks.deferred<void>(),
    aborted: context.mocks.deferred<void>(),
    release: context.mocks.deferred<void>(),
    answered: context.mocks.deferred<void>(),
  };
  context.mocks.api(
    customConnectorValuesContract.set,
    async ({ body, request, respond }) => {
      const secret = body.values.find((value) => {
        return value.key === "secret";
      })?.value;
      if (secret === "first-secret") {
        request.signal.addEventListener(
          "abort",
          () => {
            first.aborted.resolve();
          },
          { once: true },
        );
        first.started.resolve();
        await first.release.promise;
        first.answered.resolve();
        return respond(200, {
          ...connector,
          connectionId: "e0000000-0000-4000-a000-000000000e52",
        });
      }
      return respond(200, { ...connector, connectionId: CONNECTION_ID });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return respond(
        200,
        customConnectorAccount(connector.id, { id: params.connectionId }),
      );
    },
  );
  await setupPage({ context, path: "/connectors?scope=custom" });
  const firstDialog = await openConnect();
  await fill(within(firstDialog).getByLabelText("Secret"), "first-secret");
  click(getConnectorAction("button", "Save", firstDialog));
  await first.started.promise;

  await userEvent.keyboard("{Escape}");

  await waitFor(() => {
    expect(firstDialog).not.toBeInTheDocument();
  });
  await first.aborted.promise;

  const secondDialog = await openConnect();
  const secret = within(secondDialog).getByLabelText("Secret");
  expect(secret).toHaveValue("");
  await fill(secret, "second-secret");
  first.release.resolve();
  await first.answered.promise;
  expect(within(secondDialog).getByLabelText("Secret")).toHaveValue(
    "second-secret",
  );

  click(getConnectorAction("button", "Save", secondDialog));

  await expect(
    screen.findByRole("dialog", { name: "Name your Acme Search account" }),
  ).resolves.toBeInTheDocument();
  expect(secondDialog).not.toBeInTheDocument();
});

test("custom-connector-delete-lifecycle-001 a late delete result updates the directory while preserving the new form", async () => {
  const first = customConnector({ displayName: "First API" });
  let entries = [first];
  const release = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(
    customConnectorByIdContract.delete,
    async ({ params, respond }) => {
      received.resolve();
      await release.promise;
      entries = entries.filter((item) => {
        return item.id !== params.id;
      });
      return respond(204);
    },
  );
  await setupPage({ context, path });
  await screen.findByText("First API");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Delete", { selector: '[role="menuitem"]' }));
  const confirmation = await screen.findByRole("dialog");
  click(await findFastControl("button", "Delete", confirmation));
  await received.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  click(await findFastControl("button", "New custom connector"));
  const next = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  const field = within(next).getByPlaceholderText("Acme API");
  await fill(field, "Second API draft");
  release.resolve();
  await screen.findByText(
    "Add an HTTP API or MCP server for your organization to use.",
  );
  expect(next).toBeInTheDocument();
  expect(field).toHaveValue("Second API draft");
});

test("custom-connector-oauth-public-client-001 enforces PKCE and clears confidential credentials when selecting a public client", async () => {
  const submitted = context.mocks.deferred<unknown>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [] });
  });
  context.mocks.api(customConnectorsContract.create, ({ body, respond }) => {
    submitted.resolve(body);
    return respond(
      201,
      customConnector({
        displayName: body.displayName,
        authMode: "oauth",
        oauthConfig:
          body.authMode === "oauth" && body.oauthConfig
            ? {
                providerAdapter: body.oauthConfig.providerAdapter,
                clientId: body.oauthConfig.clientId,
                authorizationUrl: body.oauthConfig.authorizationUrl,
                tokenUrl: body.oauthConfig.tokenUrl,
                tokenEndpointAuthMethod:
                  body.oauthConfig.tokenEndpointAuthMethod,
                pkceMethod: body.oauthConfig.pkceMethod,
                scopes: [...body.oauthConfig.scopes],
                authorizationParams: {
                  ...body.oauthConfig.authorizationParams,
                },
              }
            : undefined,
      }),
    );
  });

  await setupPage({ context, path });
  click(await findFastControl("button", "New custom connector"));
  const dialog = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  await fill(within(dialog).getByPlaceholderText("Acme API"), "Public OAuth");
  await fill(
    within(dialog).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://api.public.test/v1/",
  );
  await chooseConnectorAuthentication(dialog, "Custom OAuth app");
  await fill(
    within(dialog).getByLabelText("Authorization URL"),
    "https://auth.public.test/authorize",
  );
  await fill(
    within(dialog).getByLabelText("Token URL"),
    "https://auth.public.test/token",
  );
  await fill(within(dialog).getByLabelText("Client ID"), "public-client-id");

  expect(within(dialog).getByLabelText("Client secret")).toBeInTheDocument();
  expect(getConnectorAction("button", "Create", dialog)).toBeDisabled();
  await fill(
    within(dialog).getByLabelText("Client secret"),
    "discard-confidential-secret",
  );
  click(within(dialog).getByText("OAuth options"));
  const pkce = within(dialog).getByRole("combobox", { name: "PKCE" });
  click(pkce);
  click(await screen.findByRole("option", { name: "None" }));

  click(
    within(dialog).getByRole("combobox", {
      name: "Token endpoint authentication",
    }),
  );
  click(await screen.findByRole("option", { name: "None (public client)" }));

  expect(
    within(dialog).queryByLabelText("Client secret"),
  ).not.toBeInTheDocument();
  expect(pkce).toHaveTextContent("S256");
  const authentication = within(dialog).getByRole("combobox", {
    name: "Token endpoint authentication",
  });
  click(authentication);
  click(
    await screen.findByRole("option", {
      name: "Client secret in request body",
    }),
  );
  expect(within(dialog).getByLabelText("Client secret")).toHaveValue("");
  expect(getConnectorAction("button", "Create", dialog)).toBeDisabled();
  click(authentication);
  click(await screen.findByRole("option", { name: "None (public client)" }));
  const createButton = getConnectorAction("button", "Create", dialog);
  expect(createButton).toBeEnabled();

  click(createButton);
  const payload = await submitted.promise;
  expect(payload).toMatchObject({
    authMode: "oauth",
    oauthConfig: {
      clientId: "public-client-id",
      tokenEndpointAuthMethod: "none",
      pkceMethod: "S256",
    },
  });
  expect(payload).not.toMatchObject({
    oauthConfig: { clientSecret: expect.anything() },
  });
});

test("custom-connector-oauth-public-client-002 requires entering a secret when switching a public client to confidential", async () => {
  const existing = customConnector({
    displayName: "Public OAuth",
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "public-client-id",
      authorizationUrl: "https://auth.public.test/authorize",
      tokenUrl: "https://auth.public.test/token",
      tokenEndpointAuthMethod: "none",
      pkceMethod: "S256",
      scopes: ["read"],
      authorizationParams: {},
    },
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [existing] });
  });

  await setupPage({ context, path });
  await screen.findByText("Public OAuth");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const dialog = await screen.findByRole("dialog");

  expect(
    within(dialog).queryByLabelText("Client secret"),
  ).not.toBeInTheDocument();
  expect(getConnectorAction("button", "Save", dialog)).toBeEnabled();

  click(
    within(dialog).getByRole("combobox", {
      name: "Token endpoint authentication",
    }),
  );
  click(
    await screen.findByRole("option", {
      name: "Client secret in request body",
    }),
  );

  const secretInput = within(dialog).getByLabelText("Client secret");
  expect(secretInput).toBeInTheDocument();
  expect(
    within(dialog).queryByText(
      "Leave the client secret blank to keep the stored value.",
    ),
  ).not.toBeInTheDocument();
  expect(getConnectorAction("button", "Save", dialog)).toBeDisabled();

  await fill(secretInput, "new-confidential-secret");
  expect(getConnectorAction("button", "Save", dialog)).toBeEnabled();
});

test("custom-connector-oauth-edit-001 ignores authorizationParams key order on non-OAuth edits without disconnect confirmation", async () => {
  const existing = customConnector({
    displayName: "Key Order OAuth",
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "client-1",
      authorizationUrl: "https://auth.example.test/authorize",
      tokenUrl: "https://auth.example.test/token",
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read"],
      // Simulate PostgreSQL jsonb key order (length ASC, then lexicographical).
      authorizationParams: {
        prompt: "consent",
        resource: "https://api.example.test/v1/",
        access_type: "offline",
      },
    },
  });
  let entries = [existing];
  const submitted = context.mocks.deferred<unknown>();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    submitted.resolve(body);
    const updated = { ...existing, displayName: body.displayName };
    entries = [updated];
    return respond(200, updated);
  });

  await setupPage({ context, path });
  await screen.findByText("Key Order OAuth");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const dialog = await screen.findByRole("dialog");

  await fill(within(dialog).getByPlaceholderText("Acme API"), "Renamed OAuth");

  click(getConnectorAction("button", "Save", dialog));
  const payload = (await submitted.promise) as {
    readonly oauthConfig?: {
      readonly authorizationParams: Readonly<Record<string, string>>;
    };
  };
  expect(
    Object.keys(payload.oauthConfig?.authorizationParams ?? {}),
  ).toStrictEqual(["access_type", "prompt", "resource"]);

  expect(
    screen.queryByRole("dialog", {
      name: "Disconnect existing OAuth connections?",
    }),
  ).not.toBeInTheDocument();
  await expect(screen.findByText("Renamed OAuth")).resolves.toBeInTheDocument();
});

test("custom-connector-oauth-edit-002 confirms disconnecting OAuth accounts when editing an MCP endpoint", async () => {
  const existing = mcpCustomConnector({
    displayName: "OAuth MCP",
    endpoint: "https://mcp-old.example.test/mcp",
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "mcp-client",
      authorizationUrl: "https://auth.example.test/authorize",
      tokenUrl: "https://auth.example.test/token",
      tokenEndpointAuthMethod: "none",
      pkceMethod: "S256",
      scopes: ["mcp.read"],
      authorizationParams: {},
    },
  });
  let entries = [existing];
  let updateCalls = 0;
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: entries });
  });
  context.mocks.api(customConnectorByIdContract.update, ({ body, respond }) => {
    updateCalls += 1;
    const updated =
      body.kind === "mcp" ? { ...existing, endpoint: body.endpoint } : existing;
    entries = [updated];
    return respond(200, updated);
  });

  await setupPage({ context, path });
  await screen.findByText("OAuth MCP");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const dialog = await screen.findByRole("dialog");

  await fill(
    within(dialog).getByLabelText(/^MCP endpoint/),
    "https://mcp-new.example.test/mcp",
  );
  click(getConnectorAction("button", "Save", dialog));

  const confirm = await screen.findByRole("dialog", {
    name: "Disconnect existing OAuth connections?",
  });
  expect(updateCalls).toBe(0);

  click(getConnectorAction("button", "Save and disconnect", confirm));
  await waitFor(() => {
    expect(updateCalls).toBe(1);
  });
});

test("custom-connector-oauth-edit-003 requires a new client secret when changing confidential client identity or provider URLs", async () => {
  const existing = customConnector({
    displayName: "Confidential OAuth",
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "old-client-id",
      authorizationUrl: "https://auth.example.test/authorize",
      tokenUrl: "https://auth.example.test/token",
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read"],
      authorizationParams: {},
    },
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [existing] });
  });

  await setupPage({ context, path });
  await screen.findByText("Confidential OAuth");
  click(await findFastControl("button", "More options"));
  click(await screen.findByText("Edit", { selector: '[role="menuitem"]' }));
  const dialog = await screen.findByRole("dialog");

  expect(
    within(dialog).getByText(
      "Leave the client secret blank to keep the stored value.",
    ),
  ).toBeInTheDocument();
  expect(getConnectorAction("button", "Save", dialog)).toBeEnabled();

  await fill(within(dialog).getByLabelText("Client ID"), "new-client-id");

  expect(
    within(dialog).queryByText(
      "Leave the client secret blank to keep the stored value.",
    ),
  ).not.toBeInTheDocument();
  expect(getConnectorAction("button", "Save", dialog)).toBeDisabled();

  await fill(
    within(dialog).getByLabelText("Client secret"),
    "rotated-client-secret",
  );
  expect(getConnectorAction("button", "Save", dialog)).toBeEnabled();
});
