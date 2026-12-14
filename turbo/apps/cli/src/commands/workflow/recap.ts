import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { parse } from "yaml";
import { workflowRecapSchema } from "@okouai/api-contracts/validators/workflow-recap";

export function readWorkflowRecapFile(path: string | undefined) {
  if (!path) return {};
  const value: unknown = parse(readFileSync(path, "utf-8"), {
    maxAliasCount: 0,
  });
  const recap = workflowRecapSchema.parse(value);
  // One key for the entire request, including transport retries.
  return { recap, recapOperationId: randomUUID() };
}
