import { pgTable } from "drizzle-orm/pg-core";
import { connectorColumns } from "../columns/connector";

/** Application mapping. Physical DDL lives in the schema. */
export const connectors = pgTable("connectors", connectorColumns());
