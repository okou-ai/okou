import {
  array,
  literal,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { connectorSlugSchema } from "@okouai/connectors/connector-identity";

const label = string().trim().min(1).max(120);
export const workflowRecapSchema = object({
  icon: connectorSlugSchema.optional(),
  steps: array(
    object({
      title: label,
      description: string().trim().min(1).max(360).optional(),
      connectors: array(connectorSlugSchema).max(8).optional(),
    }).strict(),
  )
    .min(1)
    .max(12),
  outputs: array(label).max(8),
  mermaid: string()
    .trim()
    .regex(
      /^(?:flowchart|graph)\s+(?:TD|TB|BT|LR|RL)[\s;]+\S/u,
      "Provide a Mermaid flowchart starting with a direction such as flowchart TD",
    )
    .refine((source) => {
      return !source.includes("```");
    }, "Provide bare Mermaid source without Markdown fences"),
})
  .strict()
  .refine((recap) => {
    return new TextEncoder().encode(JSON.stringify(recap)).length <= 16384;
  }, "Keep the workflow recap within 16 KiB");

export type WorkflowRecap = zInfer<typeof workflowRecapSchema>;

export const workflowRecapCardSchema = object({
  version: literal(1),
  workflowId: uuid().optional(),
  name: string().min(1).max(64),
  displayName: string().max(256).nullable(),
  recap: workflowRecapSchema,
}).strict();
export type WorkflowRecapCard = zInfer<typeof workflowRecapCardSchema>;

const opening = "```workflow-recap\n";
const closing = "\n```";

export function startsWithWorkflowRecap(content: string): boolean {
  return content.startsWith(opening);
}

// One closed, standalone message. JSON keeps free text on a single line, even
// when a step contains Markdown fences. No lookup of the live workflow.
export function formatWorkflowRecap(card: WorkflowRecapCard): string {
  return opening + JSON.stringify(card) + closing;
}

export function readWorkflowRecap(content: string): WorkflowRecapCard | null {
  if (!startsWithWorkflowRecap(content) || content.length > 24000) return null;
  const text = content.trimEnd();
  if (!text.endsWith(closing)) return null;
  let value: unknown;
  try {
    value = JSON.parse(text.slice(opening.length, -closing.length));
  } catch {
    return null;
  }
  const parsed = workflowRecapCardSchema.safeParse(value);
  return parsed.success ? parsed.data : null;
}
