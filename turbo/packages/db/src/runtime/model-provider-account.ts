import { pgTable } from "drizzle-orm/pg-core";
import { modelProviderAccountColumns } from "../columns/model-provider-account";

// Only outgoing Workers use the cached-at and two reset columns until #58941.
export const modelProviderAccounts = pgTable(
  "model_provider_accounts",
  modelProviderAccountColumns(),
);
