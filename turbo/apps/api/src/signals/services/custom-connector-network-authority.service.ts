import { command } from "ccstate";
import { and, eq, gte, lt } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type { CustomConnectorNetworkIntent } from "@okouai/api-contracts/validators/custom-connector-network";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { writeDb$ } from "../external/db";
import { createMcpOAuthSafeFetch } from "./mcp-oauth-safe-fetch.service";
import { CustomConnectorNetworkError } from "./custom-connector-network-error";
import type { CustomConnectorRow } from "./custom-connector.service";

interface NetworkFetchSetup {
  readonly connector: CustomConnectorRow;
}

export const prepareCustomConnectorNetworkFetch$ = command(
  ({ set }, args: NetworkFetchSetup, signal: AbortSignal) => {
    const { connector } = args;
    signal.throwIfAborted();
    return {
      fetch: createMcpOAuthSafeFetch(async (_request, requestSignal) => {
        await set(
          resolveCustomConnectorNetworkAdmission$,
          {
            orgId: connector.orgId,
            connectorId: connector.id,
            definitionUpdatedAt: connector.updatedAt,
          },
          requestSignal,
        );
        return {};
      }),
    };
  },
);

interface NetworkAdmissionArgs {
  readonly orgId: string;
  readonly connectorId: string;
  readonly definitionUpdatedAt: Date;
}

function customConnectorNetworkAdmissionReadQuery(args: NetworkAdmissionArgs) {
  return new QueryBuilder()
    .select({
      definitionUpdatedAt: orgCustomConnectors.updatedAt,
    })
    .from(orgCustomConnectors)
    .where(
      and(
        eq(orgCustomConnectors.id, args.connectorId),
        eq(orgCustomConnectors.orgId, args.orgId),
        eq(orgCustomConnectors.enabled, true),
        gte(orgCustomConnectors.updatedAt, args.definitionUpdatedAt),
        lt(
          orgCustomConnectors.updatedAt,
          new Date(args.definitionUpdatedAt.getTime() + 1),
        ),
      ),
    )
    .limit(1);
}

export const resolveCustomConnectorNetworkAdmission$ = command(
  async (
    { set },
    args: NetworkAdmissionArgs,
    signal: AbortSignal,
  ): Promise<CustomConnectorNetworkIntent> => {
    const admissionQuery =
      customConnectorNetworkAdmissionReadQuery(args).as("network_authority");
    const [row] = await set(writeDb$).select().from(admissionQuery);
    signal.throwIfAborted();
    if (!row) {
      throw new CustomConnectorNetworkError();
    }
    return { kind: "direct" };
  },
);
