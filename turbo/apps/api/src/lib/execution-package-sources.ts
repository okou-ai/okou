import { array, object, string, unknown, uuid } from "zod";

export const executionPackageSourcesSchema = object({
  memberInstructions: unknown(),
  workflows: array(
    object({ id: uuid(), name: string(), contentBundle: unknown() }),
  ),
});
