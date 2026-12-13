import { sql, type SQLWrapper } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { networkConfigTable } from "./network-config-model";
import type { NetworkMutationArgs } from "./network-config-mutation-query";

export function networkConfigMutationValues(
  args: Exclude<NetworkMutationArgs, { operation: "delete" }>,
  effective: SQLWrapper,
) {
  const table = networkConfigTable(args.provider);
  const advanced = {
    revision: sql`${table.revision} + 1`,
    generation: sql`${table.generation} + CASE WHEN ${effective} THEN 1 ELSE 0 END`,
    updatedAt: nowDate(),
  };
  if (args.operation === "update") {
    return { ...advanced, name: args.name, ...args.encrypted };
  }
  return {
    ...advanced,
    scope:
      args.operation === "promote"
        ? ("organization" as const)
        : ("personal" as const),
    userId: args.operation === "promote" ? null : args.owner.userId,
  };
}
