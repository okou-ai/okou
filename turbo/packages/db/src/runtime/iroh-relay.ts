import { pgTable } from "drizzle-orm/pg-core";
import { irohRelayNodeColumns } from "../columns/iroh-relay";

export const irohRelayNodes = pgTable(
  "iroh_relay_nodes",
  irohRelayNodeColumns(),
);
