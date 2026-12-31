import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorDirectoryRow } from "@okouai/api-contracts/contracts/connector-sync";
import { accept } from "../lib/accept.ts";
import type { ApiClientFactory } from "./api-client.ts";

// Inspect only known IDs. The directory supplies membership and defaults.
// Current OAuth scope, setup and expiry never enter persistent storage.
export async function inspectBuiltinAccounts(
  createClient: ApiClientFactory,
  rows: readonly ConnectorDirectoryRow[],
) {
  const client = createClient(connectorAccountsContract);
  const accounts = new Map<string, ConnectorAccountConnection>();
  const batchSize = 256;
  for (let offset = 0; offset < rows.length; offset += batchSize) {
    const batch = rows.slice(offset, offset + batchSize);
    const { body } = await accept(
      client.inspect({
        query: { includeSetup: "true" },
        body: {
          selections: batch.map((row) => {
            return {
              connectionId: row.id,
              target: {
                kind: "builtin" as const,
                connectorSlug: row.connectorSlug,
              },
            };
          }),
        },
      }),
      [200],
    );
    if (body.results.length !== batch.length) {
      throw new Error("Incomplete connector inspection");
    }
    for (const [index, result] of body.results.entries()) {
      const row = batch[index];
      if (
        !row ||
        result.connectionId !== row.id ||
        result.target.kind !== "builtin" ||
        result.target.connectorSlug !== row.connectorSlug
      ) {
        throw new Error("Unexpected connector inspection target");
      }
      if (result.kind === "unavailable") {
        continue;
      }
      if (!result.setup) {
        // An older server accepted the request without supporting live setup.
        return undefined;
      }
      accounts.set(row.id, {
        id: row.id,
        target: result.target,
        displayName: row.displayName,
        authMethod: result.authMethod,
        isDefault: row.isDefault,
        externalEmail: row.externalEmail,
        externalId: row.externalId,
        externalUsername: row.externalUsername,
        createdAt: row.createdAt,
        updatedAt: row.updatedAt,
        configuredFieldKeys: result.configuredFieldKeys,
        missingRequiredFields: result.missingRequiredFields,
        connectionStatus: result.connectionStatus,
        reconnectReason: result.reconnectReason,
        ...result.setup,
      });
    }
  }
  return accounts;
}
