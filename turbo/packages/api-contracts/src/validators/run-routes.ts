import {
  array,
  boolean,
  discriminatedUnion,
  enum as zEnum,
  literal,
  number,
  object,
  record,
  string,
  type infer as zInfer,
} from "zod";
import {
  executionFirewallBuiltinEntrySchema,
  executionFirewallInlineEntrySchema,
  networkPoliciesSchema,
} from "@okouai/connectors/firewall-contracts";

const runContextStorageMountKindSchema = zEnum([
  "memory",
  "instructions",
  "skill",
  "template",
]);

const runContextStorageMountOutcomeSchema = zEnum([
  "applied",
  "reused",
  "empty",
  "skipped",
  "failed",
]);

export const runContextStorageMountSchema = object({
  kind: runContextStorageMountKindSchema,
  name: string(),
  mountPath: string(),
  version: string(),
  writeback: boolean(),
  outcome: runContextStorageMountOutcomeSchema,
  archiveBytes: number().int().nonnegative().optional(),
});

const runContextExecutionInlineFirewallSchema =
  executionFirewallInlineEntrySchema.shape.firewall.extend({
    kind: literal("inline"),
    customConnectorId:
      executionFirewallInlineEntrySchema.shape.customConnectorId,
    sourceId: executionFirewallInlineEntrySchema.shape.sourceId,
  });

const runContextFirewallSchema = discriminatedUnion("kind", [
  executionFirewallBuiltinEntrySchema,
  runContextExecutionInlineFirewallSchema,
]);

/**
 * Run context snapshot — launch-time execution context for debugging.
 * Environment secret values are redacted. Firewall auth retains the prepared
 * execution templates, including secret references, but never resolves them.
 * Diagnostic values come from Axiom; the database only authorizes the read and
 * supplies query-time anchors. Vars are the original admitted launch variables,
 * before prepared-context overrides, with known secret values redacted.
 * Null vars means no capture; an empty object means captured empty variables.
 */
export const runContextResponseSchema = object({
  prompt: string(),
  appendSystemPrompt: string().nullable(),
  runId: string(),
  sessionId: string().nullable(),
  cliAgentType: string().optional(),
  secretNames: array(string()),
  vars: record(string(), string()).nullable(),
  environment: record(string(), string()),
  firewalls: array(runContextFirewallSchema),
  networkPolicies: networkPoliciesSchema.nullable(),
  storageMounts: array(runContextStorageMountSchema),
  cleanupPaths: array(string()).optional(),
  featureFlags: record(string(), boolean()).nullable(),
});

export type RunContextStorageMountKind = zInfer<
  typeof runContextStorageMountKindSchema
>;
export type RunContextStorageMountOutcome = zInfer<
  typeof runContextStorageMountOutcomeSchema
>;
export type RunContextStorageMount = zInfer<
  typeof runContextStorageMountSchema
>;
