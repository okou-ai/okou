import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { workflowRecapSchema } from "@okouai/api-contracts/validators/workflow-recap";

export function readWorkflowRecapFile(path: string | undefined) {
  if (!path) return {};
  const text = readFileSync(path, "utf-8");
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    throw new Error("Provide a valid JSON file for --recap-file.");
  }
  const recap = workflowRecapSchema.parse(value);
  // One key for the entire request, including transport retries.
  return { recap, recapOperationId: randomUUID() };
}
