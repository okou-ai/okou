import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { tailscaleContract } from "@okouai/api-contracts/contracts/tailscale";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockRemoteInventory,
  sshHost,
  remoteId,
  REMOTE_TIMESTAMP,
} from "./connectors-remote-control-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();

function fixture(
  provider: "cloudflare" | "tailscale",
  scope: "personal" | "organization" = "personal",
) {
  const config = {
    id: remoteId("c", 90),
    name: "Office network",
    scope,
    revision: 3,
    generation: 1,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    sshHosts: [],
    vncHosts: [],
  };
  const tailscale = { ...config, tags: ["tag:office"] };
  mockRemoteInventory(
    context,
    provider === "cloudflare"
      ? { cloudflare: [config] }
      : { tailscale: [tailscale] },
  );
  return provider === "tailscale" ? tailscale : config;
}

async function open(provider: "cloudflare" | "tailscale", id: string) {
  await setupPage({
    context,
    path: `/connectors?scope=private-network&remoteResource=${provider}:${id}`,
    featureSwitches: {
      [FeatureSwitchKey.PrivateNetworkSettings]: true,
      [FeatureSwitchKey.PrivateNetworkDialog]: true,
      [FeatureSwitchKey.RemoteDevices]: false,
    },
  });
  return await screen.findByRole("dialog", {
    name: "Private network settings",
  });
}

test("Creation and existing settings remain separate when both switches are enabled", async () => {
  fixture("cloudflare");
  await setupPage({
    context,
    path: "/connectors?scope=private-network",
    featureSwitches: {
      [FeatureSwitchKey.PrivateNetworkSettings]: true,
      [FeatureSwitchKey.PrivateNetworkDialog]: true,
      [FeatureSwitchKey.RemoteDevices]: false,
    },
  });
  click(await findFastControl("button", "Add network"));
  const creation = await screen.findByRole("dialog", {
    name: "Add a private network",
  });
  await screen.findByLabelText("Network name");
  click(await findFastControl("button", "Cancel", creation));
  await waitFor(() => {
    expect(creation).not.toBeInTheDocument();
  });
  click(await findFastControl("link", "Office network"));
  await screen.findByRole("dialog", { name: "Private network settings" });
  await expect(screen.findByLabelText("Network name")).resolves.toHaveValue(
    "Office network",
  );
  await expect(
    findFastControl("button", "Save changes"),
  ).resolves.toBeDisabled();
});

test.each(["cloudflare", "tailscale"] as const)(
  "%s settings open directly, save the name and close to the network list",
  async (provider) => {
    const config = fixture(provider);
    const writes: unknown[] = [];
    context.mocks.api(cloudflareAccessContract.update, ({ body, respond }) => {
      writes.push(body);
      config.name = body.name ?? config.name;
      return respond(200, { ...config, revision: 4 });
    });
    context.mocks.api(tailscaleContract.update, ({ body, respond }) => {
      writes.push(body);
      config.name = body.name ?? config.name;
      return respond(200, { ...config, tags: ["tag:office"], revision: 4 });
    });
    await open(provider, config.id);
    const name = await screen.findByLabelText("Network name");
    const save = await findFastControl("button", "Save changes");
    expect(save).toBeDisabled();
    expect(queryFastControl("button", "Back")).not.toBeInTheDocument();
    expect(queryFastControl("button", "Edit network")).not.toBeInTheDocument();
    expect(screen.getByText("No connections yet")).toBeInTheDocument();
    await fill(name, "Updated office");
    await waitFor(() => {
      return expect(save).toBeEnabled();
    });
    click(save);
    await waitFor(() => {
      return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    expect(writes).toHaveLength(1);
    expect(writes[0]).toMatchObject({
      name: "Updated office",
      expectedRevision: 3,
    });
    expect(writes[0]).not.toHaveProperty("credentials");
    await expect(
      screen.findByText("Updated office"),
    ).resolves.toBeInTheDocument();
  },
);

test.each(["cloudflare", "tailscale"] as const)(
  "%s replacement stays inline and cancellation removes the credential fields",
  async (provider) => {
    const config = fixture(provider);
    await open(provider, config.id);
    click(await findFastControl("button", "Replace"));
    const id = await screen.findByLabelText("Client ID");
    const secret = screen.getByLabelText("Client Secret");
    const save = await findFastControl("button", "Save changes");
    expect(save).toBeDisabled();
    await fill(id, "replacement-id");
    await fill(secret, "replacement-secret");
    await waitFor(() => {
      return expect(save).toBeEnabled();
    });
    click(await findFastControl("button", "Cancel replacement"));
    await waitFor(() => {
      return expect(
        screen.queryByLabelText("Client Secret"),
      ).not.toBeInTheDocument();
    });
    expect(save).toBeDisabled();
    click(await findFastControl("button", "Cancel"));
    await waitFor(() => {
      return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  },
);

test.each(["Cancel", "Close", "Escape"])(
  "%s protects unsaved settings and discards only after confirmation",
  async (action) => {
    const config = fixture("cloudflare");
    await open("cloudflare", config.id);
    await fill(
      await screen.findByLabelText("Network name"),
      "Unsubmitted draft",
    );
    if (action === "Escape") {
      await userEvent.keyboard("{Escape}");
    } else {
      click(await findFastControl("button", action));
    }
    const confirmation = await screen.findByRole("dialog", {
      name: "Discard changes?",
    });
    click(await findFastControl("button", "Continue editing", confirmation));
    await waitFor(() => {
      return expect(
        screen.queryByRole("dialog", { name: "Discard changes?" }),
      ).not.toBeInTheDocument();
    });
    expect(screen.getByLabelText("Network name")).toHaveValue(
      "Unsubmitted draft",
    );
    click(await findFastControl("button", "Cancel"));
    click(await findFastControl("button", "Discard changes"));
    await waitFor(() => {
      return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    expect(config.name).toBe("Office network");
  },
);

test("Organization members see the same settings without management controls", async () => {
  context.mocks.data.org({
    id: "org_default",
    name: "Engineering",
    role: "member",
  });
  const config = fixture("cloudflare", "organization");
  await open("cloudflare", config.id);
  await expect(screen.findByLabelText("Network name")).resolves.toHaveAttribute(
    "readonly",
  );
  expect(queryFastControl("button", "Replace")).not.toBeInTheDocument();
  expect(queryFastControl("button", "Delete network")).not.toBeInTheDocument();
  expect(queryFastControl("button", "Save changes")).not.toBeInTheDocument();
  await expect(
    findFastControl("radio", /Organization members/),
  ).resolves.toHaveAttribute("aria-disabled", "true");
});

test("A linked connection returns to settings with Back and leaves the modal with Close", async () => {
  const config = fixture("cloudflare");
  const host = sshHost(91, "Office SSH");
  mockRemoteInventory(context, {
    ssh: [host],
    cloudflare: [
      { ...config, sshHosts: [{ id: host.id, displayName: host.displayName }] },
    ],
  });
  await open("cloudflare", config.id);
  await screen.findByLabelText("Network name");
  const remove = await findFastControl("button", "Delete network");
  expect(remove).toBeDisabled();
  expect(remove).toHaveAccessibleDescription(/SSH or VNC hosts.*rebind/i);
  click(await findFastControl("link", "Office SSHSSH"));
  await screen.findByRole("dialog", { name: host.displayName });
  click(await findFastControl("button", "Cancel"));
  await screen.findByLabelText("Network name");
  click(await findFastControl("link", "Office SSHSSH"));
  await screen.findByRole("dialog", { name: host.displayName });
  click(await findFastControl("button", "Close"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  await expect(
    screen.findByText("Office network"),
  ).resolves.toBeInTheDocument();
});

test.each(["cloudflare", "tailscale"] as const)(
  "%s deletion cancellation returns to editable settings",
  async (provider) => {
    const config = fixture(provider);
    await open(provider, config.id);
    await screen.findByLabelText("Network name");
    click(await findFastControl("button", "Delete network"));
    await waitFor(() => {
      expect(screen.queryByLabelText("Network name")).not.toBeInTheDocument();
    });
    click(await findFastControl("button", "Back"));
    await expect(screen.findByLabelText("Network name")).resolves.toHaveValue(
      "Office network",
    );
    await fill(screen.getByLabelText("Network name"), "Retained settings");
    await expect(
      findFastControl("button", "Save changes"),
    ).resolves.toBeEnabled();
  },
);

test("A modified connection link stays native and keyboard navigation protects the draft", async () => {
  const config = fixture("cloudflare");
  const host = sshHost(92, "Office SSH");
  mockRemoteInventory(context, {
    ssh: [host],
    cloudflare: [
      { ...config, sshHosts: [{ id: host.id, displayName: host.displayName }] },
    ],
  });
  await open("cloudflare", config.id);
  await fill(await screen.findByLabelText("Network name"), "Unsaved office");
  const link = await findFastControl("link", "Office SSHSSH");
  const activation = context.mocks.deferred<boolean>();
  document.addEventListener(
    "click",
    (event) => {
      activation.resolve(event.defaultPrevented);
    },
    { once: true, signal: context.signal },
  );
  const user = userEvent.setup();
  await user.keyboard("{Meta>}");
  await user.click(link);
  await user.keyboard("{/Meta}");
  await expect(activation.promise).resolves.toBeFalsy();
  expect(link).toHaveAttribute(
    "href",
    expect.stringContaining(`remoteResource=ssh%3A${host.id}`),
  );
  expect(screen.getByLabelText("Network name")).toHaveValue("Unsaved office");
  expect(link).toHaveFocus();
  await user.keyboard("{Enter}");
  const confirmation = await screen.findByRole("dialog", {
    name: "Discard changes?",
  });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(confirmation).not.toBeInTheDocument();
    expect(link).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  click(await findFastControl("button", "Discard changes"));
  await screen.findByRole("dialog", { name: host.displayName });
  click(await findFastControl("button", "Cancel"));
  await expect(screen.findByLabelText("Network name")).resolves.toHaveValue(
    "Office network",
  );
});

test("Sharing and renaming use the latest revision in one Save changes action", async () => {
  context.mocks.data.org({
    id: "org_default",
    name: "Engineering",
    role: "admin",
  });
  const config = fixture("cloudflare");
  const writes: unknown[] = [];
  context.mocks.api(
    cloudflareAccessContract.convertToOrganization,
    ({ respond }) => {
      config.scope = "organization";
      config.revision = 4;
      return respond(200, config);
    },
  );
  context.mocks.api(cloudflareAccessContract.update, ({ body, respond }) => {
    writes.push(body);
    config.name = body.name ?? config.name;
    return respond(200, { ...config, revision: 5 });
  });
  await open("cloudflare", config.id);
  await fill(await screen.findByLabelText("Network name"), "Shared office");
  click(await findFastControl("radio", /Organization members/));
  click(await findFastControl("button", "Save changes"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  expect(writes).toStrictEqual([
    { expectedRevision: 4, name: "Shared office" },
  ]);
  expect(config.scope).toBe("organization");
});

test("A rejected update keeps the draft and blocks an unsafe retry", async () => {
  const config = fixture("cloudflare");
  context.mocks.api(cloudflareAccessContract.update, ({ respond }) => {
    return respond(409, {
      error: { code: "CONFLICT", message: "Revision changed" },
    });
  });
  await open("cloudflare", config.id);
  const name = await screen.findByLabelText("Network name");
  await fill(name, "Retained draft");
  click(await findFastControl("button", "Save changes"));
  await screen.findByRole("alert");
  expect(name).toHaveValue("Retained draft");
  await expect(
    findFastControl("button", "Save changes"),
  ).resolves.toBeDisabled();
});

test("Deleting an organization network closes its settings after the reviewed deletion succeeds", async () => {
  context.mocks.data.org({
    id: "org_default",
    name: "Engineering",
    role: "admin",
  });
  const config = fixture("cloudflare", "organization");
  const inventory = mockRemoteInventory(context, { cloudflare: [config] });
  const requests: unknown[] = [];
  context.mocks.api(cloudflareAccessContract.impactPreview, ({ respond }) => {
    return respond(200, {
      expectedRevision: 3,
      ownHostCount: 0,
      otherHostCount: 0,
      affectedOwners: [],
      impactSnapshot: "a".repeat(64),
    });
  });
  context.mocks.api(cloudflareAccessContract.delete, ({ body, respond }) => {
    requests.push(body);
    inventory.cloudflare = [];
    return respond(204);
  });
  await open("cloudflare", config.id);
  click(await findFastControl("button", "Delete network"));
  const confirmation = await screen.findByRole("dialog", {
    name: "Delete network",
  });
  const confirm = await findFastControl(
    "button",
    "Delete network",
    confirmation,
  );
  await waitFor(() => {
    return expect(confirm).toBeEnabled();
  });
  click(confirm);
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  expect(requests).toHaveLength(1);
  expect(requests[0]).toMatchObject({
    expectedRevision: 3,
    impactSnapshot: "a".repeat(64),
  });
});

test("Linked custom connectors render in the unified connections list with a single in-use note", async () => {
  context.mocks.data.org({
    id: "org_default",
    name: "Engineering",
    role: "admin",
  });
  const config = fixture("cloudflare", "organization");
  mockRemoteInventory(context, {
    cloudflare: [
      {
        ...config,
        customConnectors: [
          {
            id: remoteId("a", 93),
            displayName: "Spark Qwen API",
            kind: "http",
          },
        ],
      },
    ],
  });
  await open("cloudflare", config.id);
  const list = await screen.findByRole("list", {
    name: "Connections using this network",
  });
  expect(list).toHaveTextContent("Spark Qwen API");
  expect(list).toHaveTextContent("HTTP API");
  expect(
    screen.queryByRole("heading", { name: "Custom connectors" }),
  ).not.toBeInTheDocument();
  expect(
    screen.getAllByText(
      "This Cloudflare Access is still in use. Unbind or rebind its dependent hosts and custom connectors first.",
    ),
  ).toHaveLength(1);
  const remove = await findFastControl("button", "Delete network");
  expect(remove).toBeDisabled();
  expect(remove).toHaveAccessibleDescription(/custom connectors/i);
});
