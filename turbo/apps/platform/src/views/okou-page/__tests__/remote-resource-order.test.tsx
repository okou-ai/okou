import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockRemoteInventory,
  REMOTE_TIMESTAMP,
  remoteId,
} from "./connectors-remote-control-test-helpers.ts";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";

const context = testContext();

function tailnet(
  index: number,
  name: string,
  overrides: Partial<TailscaleConfig> = {},
): TailscaleConfig {
  return {
    id: remoteId("a", index),
    name,
    scope: "personal",
    tags: ["tag:okou"],
    revision: 1,
    generation: 1,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    sshHosts: [],
    vncHosts: [],
    ...overrides,
  };
}

function managedNetworks(section: HTMLElement): string[] {
  return queryAllByRoleFast("link", section).flatMap((link) => {
    const label = link.getAttribute("aria-label") ?? "";
    return label ? [label] : [];
  });
}

test("Private networks are sorted within their scope", async () => {
  mockRemoteInventory(context, {
    tailscale: [
      tailnet(1, "Network-11"),
      tailnet(2, "Org-11", { scope: "organization" }),
      tailnet(3, "Network-2"),
      tailnet(4, "Android network"),
      tailnet(5, "Org-2", { scope: "organization" }),
      tailnet(6, "Network-1"),
    ],
  });

  await setupPage({
    context,
    path: "/connectors?scope=private-network",
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });

  const personal = await screen.findByRole("region", {
    name: "Personal networks",
  });
  expect(managedNetworks(personal)).toStrictEqual([
    "Android network",
    "Network-1",
    "Network-2",
    "Network-11",
  ]);
  expect(
    managedNetworks(
      screen.getByRole("region", { name: "Organization networks" }),
    ),
  ).toStrictEqual(["Org-2", "Org-11"]);
});
