import { describe, expect, it } from "vitest";
import type { CreateCustomConnectorBody } from "@okouai/api-contracts/contracts/custom-connectors";
import { testContext } from "../../../__tests__/test-context";
import { createBddApi } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const blueIcon =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADIElEQVR4nO3UIQEAIBDAwA9DM+ITAmIgduL81Gbtc4Gm+R0A/GMAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEGYAEPYABXQkoLRiQbcAAAAASUVORK5CYII=";
const orangeIcon =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAADH0lEQVR4nO3UIQEAIBDAwE9BUdKjIAZiJ85Pbc5eF2ia3wHAPwYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQYAYQ+zAiWQ/crw0wAAAABJRU5ErkJggg==";
const smallIcon =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAL0lEQVR4nO3OIQEAAAgDMMLQjPiEgBg3E/Ornr2kEhAQEBAQEBAQEBAQEBAQSAceuwbEiOkC1sUAAAAASUVORK5CYII=";

function definition(kind: "http" | "mcp"): CreateCustomConnectorBody {
  const shared = {
    displayName: "Custom icon",
    authMode: "manual" as const,
    fields: [
      { key: "token", kind: "secret" as const, label: "Token", required: true },
    ],
    headerInjections: [
      { name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" },
    ],
    queryInjections: [],
  };
  return kind === "mcp"
    ? {
        ...shared,
        kind,
        endpoint: "https://mcp.example.test/server",
        transport: "streamable-http",
      }
    : { ...shared, prefixTemplates: ["https://api.example.test/"] };
}

describe("custom connector icons", () => {
  it.each(["http", "mcp"] as const)(
    "persists, replaces and removes a %s icon without reconnecting",
    async (kind) => {
      const admin = bdd.user();
      const body = definition(kind);
      const created = await connectors.createCustomConnector(admin, {
        ...body,
        iconDataUrl: blueIcon,
      });
      expect(created.iconDataUrl).toBe(blueIcon);
      await connectors.setCustomConnectorValues(
        admin,
        created.id,
        [{ key: "token", kind: "secret", value: "member-secret" }],
        { intent: "add" },
      );
      const before = await connectors.listCustomConnectors(admin);
      expect(before[0]?.iconDataUrl).toBe(blueIcon);
      const updated = await connectors.updateCustomConnector(
        admin,
        created.id,
        { ...body, iconDataUrl: orangeIcon },
      );
      expect(updated.iconDataUrl).toBe(orangeIcon);
      expect(updated.storageVersion).toBe(created.storageVersion);
      const preserved = await connectors.updateCustomConnector(
        admin,
        created.id,
        { ...body, displayName: "Renamed by an older client" },
      );
      expect(preserved.iconDataUrl).toBe(orangeIcon);
      const cleared = await connectors.updateCustomConnector(
        admin,
        created.id,
        { ...body, iconDataUrl: null },
      );
      expect(cleared.iconDataUrl).toBeNull();
      expect(cleared.storageVersion).toBe(created.storageVersion);
      const accounts = await connectors.listCustomConnectorAccounts(
        admin,
        created.id,
      );
      expect(accounts).toHaveLength(1);
      expect(accounts[0]?.connectionStatus).toBe("connected");
    },
  );

  it("requires admin access in the connector's workspace", async () => {
    const admin = bdd.user();
    const body = definition("http");
    const connector = await connectors.createCustomConnector(admin, body);
    const member = bdd.user({ orgId: admin.orgId, orgRole: "org:member" });
    const outsider = bdd.user();
    const rejected = await connectors.requestUpdateCustomConnector(
      member,
      connector.id,
      { ...body, iconDataUrl: blueIcon },
      [403],
    );
    expect(rejected.status).toBe(403);
    const missing = await connectors.requestUpdateCustomConnector(
      outsider,
      connector.id,
      { ...body, iconDataUrl: blueIcon },
      [404],
    );
    expect(missing.status).toBe(404);
    expect(
      (await connectors.listCustomConnectors(admin))[0]?.iconDataUrl,
    ).toBeNull();
  });

  it.each([
    "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=",
    "https://example.test/icon.png",
    "data:image/png;base64,bm90LWFuLWltYWdl",
    smallIcon,
    "data:image/png;base64," + "A".repeat(180_000),
  ])(
    "rejects unsafe, malformed, wrong-size or oversized icons",
    async (iconDataUrl) => {
      const admin = bdd.user();
      const response = await connectors.requestCreateCustomConnector(
        admin,
        { ...definition("http"), iconDataUrl },
        [400],
      );
      expect(response.status).toBe(400);
      await expect(
        connectors.listCustomConnectors(admin),
      ).resolves.toStrictEqual([]);
    },
  );
});
