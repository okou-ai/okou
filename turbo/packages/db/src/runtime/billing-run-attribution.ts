import { pgTable } from "drizzle-orm/pg-core";
import { billingRunAttributionColumns } from "../columns/billing-run-attribution";

/** Application mapping. Omits migration-only compatibility columns and DDL declarations. */
export const billingRunAttribution = pgTable(
  "billing_run_attribution",
  billingRunAttributionColumns(),
);
