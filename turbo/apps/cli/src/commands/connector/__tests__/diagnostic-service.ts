import { randomUUID } from "node:crypto";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { vi } from "vitest";
import {
  catalogStatusItem,
  stubConnectorCatalogDetail,
} from "../../__tests__/helpers/connector-catalog";
import type { testContext } from "../../../test/cli-context";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";

type Cli = ReturnType<typeof testContext>;
export const origin = "https://api.okou.ai";
export const endpoint = origin + "/api/connectors/diagnostics/check";
export const target = { kind: "builtin", connectorSlug: "slack" };
export const connector = {
  target,
  label: "Slack",
  visibility: "available",
  credentialResolution: "network-boundary",
};
export const variable = "WORKSPACE_CHAT_TOKEN";
export const base = "https://slack.example.test/api";
export const configured = { status: "configured", bases: [base] };
export const environment = {
  outcome: "resolved",
  mode: "environment",
  environmentName: variable,
  connector,
  permission: null,
  run: configured,
};
export const route = {
  outcome: "resolved",
  mode: "url",
  connector,
  environmentNames: [variable],
  run: configured,
  base,
  relativePath: "/history",
  method: "GET",
  permission: {
    kind: "unknown-endpoint",
    policy: { outcome: "allow", basis: "no-policy" },
  },
};
export const thread = randomUUID();

export function diagnose(
  cli: Cli,
  body: Record<string, unknown>,
  api = origin,
  incomplete = false,
) {
  const requests: unknown[] = [];
  cli.use(
    http.post(
      api + "/api/connectors/diagnostics/check",
      async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json(body, {
          headers: incomplete
            ? { "x-okou-connector-check-aws-context": "insufficient" }
            : {},
        });
      },
    ),
  );
  return requests;
}

export function catalog(cli: Cli, ...slugs: string[]) {
  cli.use(
    stubConnectorCatalogDetail(
      slugs.map((connectorSlug) => {
        return catalogStatusItem({ connectorSlug });
      }),
      origin,
    ),
  );
}
function identity(reason: string | null = null) {
  return {
    authMethod: "oauth",
    displayName: "Reporting",
    externalUsername: null,
    externalId: null,
    externalEmail: null,
    configuredFieldKeys: [],
    missingRequiredFields: reason?.startsWith("configuration_")
      ? ["workspace"]
      : [],
    connectionStatus: reason ? "reconnect-required" : "connected",
    reconnectReason: reason,
  };
}
export function account(reason: string | null = null, isDefault = true) {
  const date = "2026-01-04T12:00:00Z";
  return {
    ...identity(reason),
    target,
    id: randomUUID(),
    isDefault,
    scopeMismatch: false,
    oauthScopes: null,
    tokenExpiresAt: null,
    createdAt: date,
    updatedAt: date,
  };
}
export const inventoryUrl = origin + "/api/connector-accounts/connections";
export function inventory(cli: Cli, ...connections: { isDefault: boolean }[]) {
  const requests: URL[] = [];
  cli.use(
    http.get(inventoryUrl, ({ request }) => {
      requests.push(new URL(request.url));
      return HttpResponse.json({
        connections,
        defaultConnection:
          connections.find((c) => {
            return c.isDefault;
          }) ?? null,
        nextCursor: null,
      });
    }),
  );
  return requests;
}

interface Selection {
  api?: string;
  slug?: string;
  reason?: string;
  state?: "absent" | "deleted" | "legacy";
  enabled?: boolean;
}

// Each Run has its own immutable selection. The Chat can allow another
// account entirely, and member defaults can change after admission.
export async function admitted(
  cli: Cli,
  {
    api = origin,
    slug = "slack",
    reason,
    state,
    enabled = true,
  }: Selection = {},
) {
  const selected = randomUUID();
  const other = randomUUID();
  const owner = { kind: "builtin", connectorSlug: slug };
  const inspections: unknown[] = [];
  const inventories: string[] = [];
  const selections = { target: owner, connectionId: selected };
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
  if (state !== "legacy") {
    const file = join(await cli.directory(), "selection.json");
    await writeFile(
      file,
      JSON.stringify({
        schemaVersion: 1,
        targets: [
          { ...owner, connectionId: state === "absent" ? null : selected },
        ],
      }),
    );
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", file);
  }
  cli.use(
    http.get(api + "/api/run/connector-accounts", ({ request }) => {
      inventories.push(request.url);
      return HttpResponse.json({
        chatThreadId: thread,
        accounts: [
          {
            target: owner,
            connectionId: other,
            displayName: "Default",
            enabled,
            isCurrent: false,
            isDefault: true,
          },
        ],
        permissionGrants: [],
      });
    }),
    http.post(api + "/api/connector-accounts/inspect", async ({ request }) => {
      inspections.push(await request.json());
      const record =
        state === "deleted"
          ? { kind: "unavailable", ...selections }
          : { kind: "available", ...selections, ...identity(reason) };
      return HttpResponse.json({ results: [record] });
    }),
  );
  return {
    selected,
    other,
    inspections,
    inventories,
    selectedAccount: { kind: "available", ...selections, ...identity(reason) },
  };
}
