import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  pgTable,
  text,
  uniqueIndex,
} from "drizzle-orm/pg-core";
import { computerUseHostColumns } from "../columns/computer-use-host";
export type { ComputerUsePermissions } from "@okouai/db/jsonb-contracts/computer-use-host";

export const computerUseHosts = pgTable(
  "computer_use_hosts",
  {
    ...computerUseHostColumns(),
    // Schema only until the last API selecting these columns drains.
    livenessMode: text("liveness_mode").default("heartbeat").notNull(),
    localPort: integer("local_port"),
    localToken: text("local_token"),
  },
  (table) => {
    return [
      check(
        "computer_use_hosts_host_kind_check",
        sql`${table.hostKind} IN ('desktop', 'standalone', 'android')`,
      ),
      uniqueIndex("idx_computer_use_hosts_active_installation")
        .on(table.orgId, table.userId, table.installationId)
        .where(sql`installation_id IS NOT NULL AND revoked_at IS NULL`),
      uniqueIndex("idx_computer_use_hosts_active_plan_slot")
        .on(table.orgId, table.userId, table.planSlot)
        .where(sql`plan_slot IS NOT NULL AND revoked_at IS NULL`),
      uniqueIndex("idx_computer_use_hosts_gateway_credential_hash")
        .on(table.nodeCredentialHash)
        .where(sql`gateway_credential_hash IS NOT NULL AND revoked_at IS NULL`),
      index("idx_computer_use_hosts_org_user").on(table.orgId, table.userId),
    ];
  },
);
