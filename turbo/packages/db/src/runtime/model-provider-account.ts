import { pgTable } from "drizzle-orm/pg-core";
import { modelProviderAccountColumns } from "../columns/model-provider-account";

// Retiring Workers still use the four physical usage columns until #58941.
export const modelProviderAccounts = pgTable(
  "model_provider_accounts",
  modelProviderAccountColumns(),
);
