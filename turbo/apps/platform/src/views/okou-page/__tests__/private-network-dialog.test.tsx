import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  tailscaleContract,
  type CreateTailscaleConfigRequest,
} from "@okouai/api-contracts/contracts/tailscale";
import {
  cloudflareAccessContract,
  type CreateCloudflareAccessConfigRequest,
} from "@okouai/api-contracts/contracts/cloudflare-access";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { getConnectorAction } from "./connector-page-test-helpers.ts";
import {
  mockRemoteInventory,
  REMOTE_TIMESTAMP,
} from "./connectors-remote-control-test-helpers.ts";

const context = testContext();

async function openDialog() {
  await setupPage({
    context,
    path: "/connectors?scope=private-network",
    featureSwitches: { [FeatureSwitchKey.PrivateNetworkDialog]: true },
  });
  await waitFor(() => {
    return expect(getConnectorAction("button", "Add network")).toBeEnabled();
  });
  click(getConnectorAction("button", "Add network"));
  const dialog = await screen.findByRole("dialog", {
    name: "Add a private network",
  });
  await within(dialog).findByLabelText("Network name");
  return dialog;
}
function credentials(provider: "Tailscale" | "Cloudflare Access") {
  return within(screen.getByRole("group", { name: provider }));
}
function action(name: string, dialog: HTMLElement) {
  return getConnectorAction("button", name, dialog);
}

// Exercise real routed pages and the existing save contracts, not mockup state.
test("Reveals invalid tags and saves a Tailscale network after correction", async () => {
  const inventory = mockRemoteInventory(context);
  const created: { body?: CreateTailscaleConfigRequest } = {};
  context.mocks.api(tailscaleContract.create, ({ body, respond }) => {
    created.body = body;
    const network = {
      id: body.id,
      name: body.name,
      tags: body.tags,
      scope: body.scope ?? "personal",
      revision: 1,
      generation: 1,
      createdAt: REMOTE_TIMESTAMP,
      updatedAt: REMOTE_TIMESTAMP,
      sshHosts: [],
      vncHosts: [],
    };
    inventory.tailscale.push(network);
    return respond(201, network);
  });
  const dialog = await openDialog();
  await fill(within(dialog).getByLabelText("Network name"), "Office network");
  await fill(
    credentials("Tailscale").getByLabelText("Client ID"),
    "client-office",
  );
  const secret = credentials("Tailscale").getByLabelText("Client Secret");
  await fill(secret, "tskey-client-office-secret");
  const tagsSummary = within(dialog).getByText("Allowed tags", {
    selector: "summary",
    exact: false,
  });
  click(tagsSummary);
  const tags = within(dialog).getByLabelText("Allowed tags");
  await fill(tags, "");
  click(tagsSummary);
  expect(tags).not.toBeVisible();

  click(action("Add network", dialog));
  expect(tags).toBeVisible();
  expect(tags).toBeInvalid();
  expect(secret).toHaveValue("tskey-client-office-secret");
  await fill(tags, "tag:okou, tag:office");
  click(action("Get credentials", dialog));
  await within(dialog).findByRole("complementary");
  expect(within(dialog).getByLabelText("Network name")).toHaveValue(
    "Office network",
  );
  click(action("Hide guide", dialog));
  expect(action("Add network", dialog)).toBeEnabled();
  click(action("Add network", dialog));
  await waitFor(() => {
    return expect(created.body).toBeDefined();
  });
  await screen.findByRole("heading", { name: "Network saved" });
  expect(created.body).toMatchObject({
    name: "Office network",
    scope: "personal",
    tags: ["tag:okou", "tag:office"],
    credentials: {
      clientId: "client-office",
      clientSecret: "tskey-client-office-secret",
    },
  });
  expect(secret).toHaveValue("");
  expect(
    within(dialog).getByText("Device connectivity has not been tested."),
  ).toBeInTheDocument();
  expect(action("Add a device", dialog)).toBeEnabled();
  click(action("Done", dialog));
  await waitFor(() => {
    return expect(
      getConnectorAction("link", "Office network"),
    ).toBeInTheDocument();
  });
});

test("Switching providers and opening help preserve each credential draft; discard clears them", async () => {
  mockRemoteInventory(context);
  const dialog = await openDialog();
  await fill(within(dialog).getByLabelText("Network name"), "Shared name");
  await fill(credentials("Tailscale").getByLabelText("Client ID"), "ts-client");
  await fill(
    credentials("Tailscale").getByLabelText("Client Secret"),
    "ts-secret",
  );
  click(within(dialog).getByRole("radio", { name: "Cloudflare Access" }));
  await screen.findByRole("group", { name: "Cloudflare Access" });
  await fill(
    credentials("Cloudflare Access").getByLabelText("Client ID"),
    "cf-client.access",
  );
  await fill(
    credentials("Cloudflare Access").getByLabelText("Client Secret"),
    "cf-secret",
  );
  click(within(dialog).getByRole("radio", { name: "Tailscale" }));
  await screen.findByRole("group", { name: "Tailscale" });
  expect(credentials("Tailscale").getByLabelText("Client Secret")).toHaveValue(
    "ts-secret",
  );
  expect(within(dialog).getByLabelText("Network name")).toHaveValue(
    "Shared name",
  );
  click(action("Get credentials", dialog));
  await within(dialog).findByRole("complementary");
  click(action("Cancel", dialog));
  const confirm = await screen.findByRole("dialog", {
    name: "Discard this setup?",
  });
  click(action("Continue editing", confirm));
  await waitFor(() => {
    return expect(confirm).not.toBeInTheDocument();
  });
  expect(credentials("Tailscale").getByLabelText("Client Secret")).toHaveValue(
    "ts-secret",
  );
  click(action("Hide guide", dialog));
  click(within(dialog).getByRole("radio", { name: "Cloudflare Access" }));
  await screen.findByRole("group", { name: "Cloudflare Access" });
  const secret =
    credentials("Cloudflare Access").getByLabelText("Client Secret");
  expect(secret).toHaveValue("cf-secret");
  click(action("Cancel", dialog));
  const discard = await screen.findByRole("dialog", {
    name: "Discard this setup?",
  });
  click(action("Discard changes", discard));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(secret).toHaveValue("");
  await waitFor(() => {
    return expect(getConnectorAction("button", "Add network")).toBeEnabled();
  });
  click(getConnectorAction("button", "Add network"));
  const reopened = await screen.findByRole("dialog", {
    name: "Add a private network",
  });
  await within(reopened).findByLabelText("Network name");
  expect(within(reopened).getByLabelText("Network name")).toHaveValue("");
  expect(credentials("Tailscale").getByLabelText("Client Secret")).toHaveValue(
    "",
  );
});

test("Cloudflare accepts both headers in one paste and keeps organization access admin-only", async () => {
  context.mocks.api(orgContract.get, ({ respond }) => {
    return respond(200, {
      id: "org_default",
      name: "Default Org",
      role: "member",
    });
  });
  const inventory = mockRemoteInventory(context);
  const created: { body?: CreateCloudflareAccessConfigRequest } = {};
  context.mocks.api(cloudflareAccessContract.create, ({ body, respond }) => {
    created.body = body;
    const network = {
      id: body.id,
      name: body.name,
      scope: body.scope ?? "personal",
      revision: 1,
      generation: 1,
      createdAt: REMOTE_TIMESTAMP,
      updatedAt: REMOTE_TIMESTAMP,
      sshHosts: [],
      vncHosts: [],
    };
    inventory.cloudflare.push(network);
    return respond(201, network);
  });
  const dialog = await openDialog();
  expect(
    within(dialog).getByRole("radio", { name: /^Organization members/ }),
  ).toHaveAttribute("aria-disabled", "true");
  click(within(dialog).getByRole("radio", { name: "Cloudflare Access" }));
  await screen.findByRole("group", { name: "Cloudflare Access" });
  await fill(within(dialog).getByLabelText("Network name"), "Office apps");
  const user = userEvent.setup();
  await user.click(
    credentials("Cloudflare Access").getByLabelText("Client ID"),
  );
  await user.paste(
    "CF-Access-Client-Id: office.access\nCF-Access-Client-Secret: office-secret",
  );
  expect(
    credentials("Cloudflare Access").getByLabelText("Client Secret"),
  ).toHaveValue("office-secret");
  expect(action("Add network", dialog)).toBeEnabled();
  click(action("Add network", dialog));
  await waitFor(() => {
    return expect(created.body).toBeDefined();
  });
  await screen.findByRole("heading", { name: "Network saved" });
  expect(created.body).toMatchObject({
    name: "Office apps",
    scope: "personal",
    credentials: { clientId: "office.access", clientSecret: "office-secret" },
  });
  click(action("Add a device", dialog));
  await screen.findByRole("heading", { name: "Add remote connection" });
  expect(new URLSearchParams(location.search).get("setupNetwork")).toBe(
    `cloudflare_access:${created.body?.id}`,
  );
  expect(document.body).not.toHaveTextContent("office-secret");
});

test("An uncertain create keeps the draft and blocks another save without exposing provider details", async () => {
  mockRemoteInventory(context);
  context.mocks.api(tailscaleContract.create, ({ respond }) => {
    return respond(500, {
      error: {
        code: "TAILSCALE_PROVIDER_ERROR",
        message: "private-provider-detail secret-781",
      },
    });
  });
  const dialog = await openDialog();
  await fill(within(dialog).getByLabelText("Network name"), "Office");
  await fill(credentials("Tailscale").getByLabelText("Client ID"), "office");
  await fill(
    credentials("Tailscale").getByLabelText("Client Secret"),
    "secret-781",
  );
  expect(action("Add network", dialog)).toBeEnabled();
  click(action("Add network", dialog));
  await within(dialog).findByRole("alert");
  expect(action("Add network", dialog)).toBeDisabled();
  expect(credentials("Tailscale").getByLabelText("Client Secret")).toHaveValue(
    "secret-781",
  );
  expect(dialog).not.toHaveTextContent("private-provider-detail");
  expect(dialog).not.toHaveTextContent("secret-781");
});

test("A direct add link initializes the dialog and retains organization scope across providers", async () => {
  mockRemoteInventory(context);
  await setupPage({
    context,
    path: "/connectors?scope=private-network&network=add",
    featureSwitches: { [FeatureSwitchKey.PrivateNetworkDialog]: true },
  });
  const dialog = await screen.findByRole("dialog", {
    name: "Add a private network",
  });
  await within(dialog).findByLabelText("Network name");
  const shared = within(dialog).getByRole("radio", {
    name: /^Organization members/,
  });
  click(shared);
  await waitFor(() => {
    return expect(shared).toHaveAttribute("aria-checked", "true");
  });
  click(within(dialog).getByRole("radio", { name: "Cloudflare Access" }));
  await screen.findByRole("group", { name: "Cloudflare Access" });
  expect(shared).toHaveAttribute("aria-checked", "true");
  const user = userEvent.setup({ delay: null });
  await user.click(
    credentials("Cloudflare Access").getByLabelText("Client ID"),
  );
  await user.paste(
    "CF-Access-Client-Id: direct.access\nCF-Access-Client-Secret: direct-secret",
  );
  await user.keyboard("{Escape}");
  const confirm = await screen.findByRole("dialog", {
    name: "Discard this setup?",
  });
  click(action("Continue editing", confirm));
  await waitFor(() => {
    return expect(confirm).not.toBeInTheDocument();
  });
  expect(
    credentials("Cloudflare Access").getByLabelText("Client Secret"),
  ).toHaveValue("direct-secret");
});

test("Saving locks the dialog without showing an uncertainty warning or sending twice", async () => {
  const inventory = mockRemoteInventory(context);
  const { promise, resolve } = createDeferredPromise<void>(context.signal);
  let requests = 0;
  context.mocks.api(tailscaleContract.create, async ({ body, respond }) => {
    requests++;
    await promise;
    const network = {
      id: body.id,
      name: body.name,
      tags: body.tags,
      scope: body.scope ?? "personal",
      revision: 1,
      generation: 1,
      createdAt: REMOTE_TIMESTAMP,
      updatedAt: REMOTE_TIMESTAMP,
      sshHosts: [],
      vncHosts: [],
    };
    inventory.tailscale.push(network);
    return respond(201, network);
  });
  const dialog = await openDialog();
  await fill(within(dialog).getByLabelText("Network name"), "Saving network");
  await fill(
    credentials("Tailscale").getByLabelText("Client ID"),
    "pending-client",
  );
  await fill(
    credentials("Tailscale").getByLabelText("Client Secret"),
    "pending-secret",
  );
  click(action("Add network", dialog));
  try {
    await waitFor(() => {
      return expect(requests).toBe(1);
    });
    expect(action("Add network", dialog)).toHaveAttribute("aria-busy", "true");
    expect(action("Cancel", dialog)).toBeDisabled();
    expect(within(dialog).queryByRole("alert")).toBeNull();
    await userEvent.setup({ delay: null }).keyboard("{Escape}");
    expect(dialog).toBeInTheDocument();
    click(action("Add network", dialog));
    expect(requests).toBe(1);
  } finally {
    resolve();
  }
  await screen.findByRole("heading", { name: "Network saved" });
});
