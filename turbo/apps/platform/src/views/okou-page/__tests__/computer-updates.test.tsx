import {
  computerUseHostsContract,
  computerUseHostSchema,
} from "@okouai/api-contracts/contracts/computer-use";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitForElementToBeRemoved } from "@testing-library/react";
import { test, expect } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

async function openComputer(
  product: "desktop" | "node",
  supportsRemoteUpdate: boolean,
  status: "online" | "offline" = "online",
) {
  const id = crypto.randomUUID();
  const displayName = "Studio";
  const lastSeenAt = "2026-12-14T12:00:00Z";
  let version = "1.9.0";
  let presenceAvailable = true;
  const requests: string[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [],
          software: { product, version, supportsRemoteUpdate },
          connections: [
            {
              id,
              displayName,
              kind: "desktop",
              lastSeenAt,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    if (!presenceAvailable) {
      return respond(503, {
        error: {
          code: "PROVIDER_UNAVAILABLE",
          message: "Computer presence is temporarily unavailable",
        },
      });
    }
    return params.hostId === id
      ? respond(
          200,
          computerUseHostSchema.parse({
            id,
            displayName,
            status,
            lastSeenAt,
            createdAt: lastSeenAt,
            appVersion: version,
            osVersion: "macOS 15",
            supportedCapabilities: [],
            permissions: { accessibility: true, screenRecording: true },
          }),
        )
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Computer-use host not found" },
        });
  });
  context.mocks.api(remoteDevicesContract.releases, ({ respond }) => {
    return respond(200, { desktop: "1.10.0", node: "1.11.0" });
  });
  context.mocks.api(
    remoteDevicesContract.update,
    ({ respond, params, body }) => {
      requests.push(params.deviceId, body.currentVersion);
      return respond(202);
    },
  );
  await setupPage({
    context,
    path: "/computers",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  const trigger = await findFastControl("button", "Update Studio?");
  expect(trigger).toHaveTextContent(/^v1\.9\.0$/u);
  click(trigger);
  const dialog = await screen.findByRole("dialog", { name: "Update Studio?" });
  return {
    id,
    dialog,
    requests,
    reconnect() {
      version = "1.10.0";
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
    losePresence() {
      presenceAvailable = false;
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
  };
}

test("a desktop update requires confirmation and a new version after reconnect", async () => {
  const { dialog, requests, id, reconnect } = await openComputer(
    "desktop",
    true,
  );
  expect(dialog).toHaveTextContent("v1.9.0 → v1.10.0");
  expect(requests).toStrictEqual([]);
  click(await findFastControl("button", "Update now", dialog));
  await screen.findByText("Updating…");
  expect(requests).toStrictEqual([id, "1.9.0"]);
  reconnect();
  await screen.findByText("v1.10.0");
});

test("a desktop update is confirmed by its new version while presence is unavailable", async () => {
  const { dialog, reconnect, losePresence } = await openComputer(
    "desktop",
    true,
  );
  const online = await screen.findByText("Online");
  click(await findFastControl("button", "Update now", dialog));
  await screen.findByText("Updating…");
  losePresence();
  await waitForElementToBeRemoved(online);
  expect(screen.getByText("Updating…")).toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  reconnect();
  await screen.findByText("v1.10.0");
});

test("an old node gets local instructions for its own release line", async () => {
  const { dialog } = await openComputer("node", false);
  expect(dialog).toHaveTextContent("v1.9.0 → v1.11.0");
  expect(dialog).toHaveTextContent("okou-node update");
});

test("an older Desktop points to the local Sparkle menu", async () => {
  const { dialog } = await openComputer("desktop", false);
  expect(dialog).toHaveTextContent("Okou → Check for Updates");
});

test("an offline computer needs to reconnect before a remote update", async () => {
  const { dialog } = await openComputer("node", true, "offline");
  expect(dialog).toHaveTextContent("Reconnect this computer before updating.");
});
