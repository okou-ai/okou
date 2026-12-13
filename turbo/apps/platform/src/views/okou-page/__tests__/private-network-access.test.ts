import { remoteMenuItem } from "./connector-page-test-helpers.ts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { tailscaleContract } from "@okouai/api-contracts/contracts/tailscale";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockRemoteInventory,
  remoteId,
  REMOTE_TIMESTAMP,
} from "./connectors-remote-control-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

const privatePage = "/connectors?scope=private-network";
function networkSettings(
  provider: "tailscale" | "cloudflare",
  error?: 403 | 409,
) {
  const server = {
    id: remoteId("c", 83),
    name: "Studio office",
    scope: "personal" as "personal" | "organization",
    revision: 6,
    generation: 3,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    sshHosts: [{ id: remoteId("b", 72), displayName: "Office build machine" }],
    vncHosts: [],
  };
  const ts = { ...server, tags: ["tag:office"] };
  const cf = { ...server };
  const row = provider === "tailscale" ? ts : cf;
  context.mocks.data.org({
    id: "org_default",
    name: "Engineering",
    role: "admin",
  });
  mockRemoteInventory(
    context,
    provider === "tailscale" ? { tailscale: [ts] } : { cloudflare: [cf] },
  );
  const transfer = context.mocks.deferred<void>(),
    received = context.mocks.deferred<void>();
  async function convert() {
    received.resolve();
    await transfer.promise;
    if (!error) {
      row.scope = "organization";
      row.revision++;
    }
  }
  context.mocks.api(
    tailscaleContract.convertToOrganization,
    async ({ respond }) => {
      await convert();
      return error
        ? respond(error, {
            error: { code: "CONFLICT", message: "Network has changed" },
          })
        : respond(200, ts);
    },
  );
  context.mocks.api(
    cloudflareAccessContract.convertToOrganization,
    async ({ respond }) => {
      await convert();
      return error
        ? respond(error, {
            error: {
              code: "FORBIDDEN",
              message: "Administrative role changed",
            },
          })
        : respond(200, cf);
    },
  );
  context.mocks.api(tailscaleContract.update, ({ body, respond }) => {
    if (body.name) {
      ts.name = body.name;
    }
    ts.revision++;
    return respond(200, ts);
  });
  context.mocks.api(cloudflareAccessContract.update, ({ body, respond }) => {
    if (body.name) {
      cf.name = body.name;
    }
    cf.revision++;
    return respond(200, cf);
  });
  return { row, transfer, received };
}
test.each([
  ["remote-control-guided-setup-133", "tailscale"],
  ["remote-control-guided-setup-134", "cloudflare"],
] as const)(
  "%s An administrator can share the edited %s network with its saved SSH reference intact",
  async (_id, provider) => {
    const { row, received, transfer } = networkSettings(provider);
    try {
      await setupPage({
        context,
        path: privatePage + "&remoteResource=" + provider + ":" + row.id,
        featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
      });
      click(await findFastControl("button", "Edit network"));
      const name = await screen.findByLabelText("Network name");
      await fill(name, "Shared office draft");
      click(await screen.findByRole("radio", { name: /Organization members/ }));
      click(await findFastControl("button", "Save"));
      await received.promise;
      expect(screen.getByRole("dialog")).toContainElement(name);
      transfer.resolve();
      await screen.findByRole("heading", { name: "Shared office draft" });
      expect(
        screen.getByText("Engineering · Organization members"),
      ).toBeVisible();
      await expect(
        screen.findByText("Office build machine"),
      ).resolves.toBeVisible();
    } finally {
      if (!transfer.settled()) {
        transfer.resolve();
      }
    }
  },
);
test.each([
  [
    "remote-control-guided-setup-136",
    "tailscale",
    409,
    /network or its linked connections changed.*draft is kept/i,
  ],
  [
    "remote-control-guided-setup-137",
    "cloudflare",
    403,
    /network is unavailable or you no longer have the required administrator permission/i,
  ],
] as const)(
  "%s A failed %s ownership transfer preserves the unsaved name and disables saving",
  async (_id, provider, status, message) => {
    const { row, transfer, received } = networkSettings(provider, status);
    try {
      await setupPage({
        context,
        path: privatePage + "&network=" + provider + "&networkEdit=" + row.id,
        featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
      });
      const name = await screen.findByLabelText("Network name");
      await fill(name, "Retained after sharing failure");
      click(await screen.findByRole("radio", { name: /Organization members/ }));
      const save = await findFastControl("button", "Save");
      click(save);
      await received.promise;
      transfer.resolve();
      await waitFor(() => {
        return expect(
          screen.getAllByRole("alert").some((el) => {
            return message.test(el.textContent ?? "");
          }),
        ).toBeTruthy();
      });
      expect(name).toHaveValue("Retained after sharing failure");
      expect(save).toBeDisabled();
      expect(screen.getByRole("dialog")).toContainElement(name);
    } finally {
      if (!transfer.settled()) {
        transfer.resolve();
      }
    }
  },
);
test("remote-control-guided-setup-048 The deletion explanation identifies the linked hosts and returns focus on dismissal", async () => {
  const { row } = networkSettings("tailscale");
  await setupPage({
    context,
    path: privatePage + "&remoteResource=tailscale:" + row.id,
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });
  const details = await screen.findByRole("dialog", {
    name: "Private network settings",
  });
  const trigger = await findFastControl(
    "button",
    "More options for " + row.name,
    details,
  );
  const remove = await remoteMenuItem(row.name, "Delete network", details);
  expect(remove).toHaveAttribute("aria-disabled", "true");
  expect(remove).toHaveAccessibleDescription(/SSH or VNC hosts.*rebind/i);
  const explanation = await screen.findByRole("menu");
  expect(explanation).toHaveTextContent(/delet/i);
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    expect(explanation).not.toBeInTheDocument();
    expect(trigger).toHaveFocus();
  });
});

const privateNetworks = "/connectors?scope=private-network";
async function press(name: string | RegExp, box?: HTMLElement) {
  click(await findFastControl("button", name, box));
}
function network() {
  return {
    id: remoteId("a", 79),
    name: "Office network",
    revision: 1,
    generation: 1,
    scope: "personal" as const,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    sshHosts: [],
    vncHosts: [],
  };
}
test("remote-control-guided-setup-079 The open network's connections retain the old server while refreshing then display its replacement", async () => {
  const original = {
    id: remoteId("e", 79),
    displayName: "Previous office server",
  };
  const edge = {
    ...network(),
    sshHosts: [{ id: original.id, displayName: original.displayName }],
  };
  mockRemoteInventory(context, { cloudflare: [edge] });
  const arrived = context.mocks.deferred<void>(),
    release = context.mocks.deferred<void>();
  let update = false;
  context.mocks.api(cloudflareAccessContract.list, async ({ respond }) => {
    if (!update) {
      return respond(200, { configs: [edge] });
    }
    if (!arrived.settled()) {
      arrived.resolve();
    }
    await release.promise;
    return respond(200, {
      configs: [
        {
          ...edge,
          sshHosts: [{ id: original.id, displayName: "Updated office server" }],
        },
      ],
    });
  });
  try {
    await setupPage({
      context,
      path: privateNetworks,
      featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
    });
    const row = await screen.findByText(edge.name);
    await press(/connections?|hosts?/i, row.closest("article") ?? undefined);
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText(original.displayName);
    update = true;
    context.mocks.ably.trigger("ssh:changed", { orgId: "org_default" });
    await arrived.promise;
    expect(row).toBeVisible();
    expect(within(dialog).getByText(original.displayName)).toBeVisible();
    release.resolve();
    await within(dialog).findByText("Updated office server");
    expect(within(dialog).queryByText(original.displayName)).toBeNull();
  } finally {
    if (!release.settled()) {
      release.resolve();
    }
  }
});
