import { sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";

export const registeredEndpointSql =
  sql`${computerUseHosts.irohTransport}->>'endpointId'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
