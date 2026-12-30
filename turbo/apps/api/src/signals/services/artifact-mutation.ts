import { artifactEvents } from "@okouai/db/schema/artifact-event";
import { sql } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { env } from "../../lib/env";

// Use in RETURNING. PostgreSQL calls the volatile publisher once per affected
// row, including conditional upserts and writes inside data-changing CTEs.
export function artifactMutation(removed = false) {
  return sql`public.artifact_mutation(${artifacts}, ${removed})`.mapWith(
    artifactEvents.seqId,
  );
}

// The immutable upload already has a unique id. Never use a mutable publication
// alias as the key for the resized rendition of this file.
export function imageCover(fileId: string, filename: string) {
  return {
    url: new URL(artifactReferencePath(fileId, filename), env("APP_URL")).href,
  };
}
