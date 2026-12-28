import { array, discriminatedUnion, number, object, uuid } from "zod";
import {
  CONNECTOR_RUNTIME_SYNC_TARGETS_MAX,
  connectorRuntimeBuiltinTargetSchema,
  connectorRuntimeCustomTargetSchema,
  connectorRuntimeTargetKey,
  runnerCancellationModeSchema,
} from "./runners";

// The sender must also check the encoded byte length after chunking.
export const RUNNER_CONTROL_MAX_BODY_BYTES = 64 * 1024;
export const RUNNER_CONTROL_MAX_RUNS = 128;
export const RUNNER_CONTROL_MAX_TARGET_PAIRS = 1024;

const canonicalId = uuid().lowercase();
const runIds = array(canonicalId)
  .max(RUNNER_CONTROL_MAX_RUNS)
  .refine((ids) => {
    return new Set(ids).size === ids.length;
  }, "Duplicate Run ID");

export const runnerActiveInputSchema = object({
  runIds: runIds.min(1),
}).strict();

export const runnerCancelSchema = runnerActiveInputSchema.extend({
  mode: runnerCancellationModeSchema,
});

export const runnerBrowserInvalidateSchema = runnerActiveInputSchema
  .extend({
    instanceId: canonicalId.nullable(),
    primaryWindowId: number().int().nonnegative().safe().optional(),
  })
  .refine(({ instanceId, primaryWindowId }) => {
    return instanceId !== null || primaryWindowId === undefined;
  }, "A window requires an instance");

const targets = array(
  discriminatedUnion("kind", [
    connectorRuntimeBuiltinTargetSchema.strict(),
    connectorRuntimeCustomTargetSchema
      .extend({ customConnectorId: canonicalId })
      .strict(),
  ]),
)
  .min(1)
  .max(CONNECTOR_RUNTIME_SYNC_TARGETS_MAX)
  .refine((items) => {
    return new Set(items.map(connectorRuntimeTargetKey)).size === items.length;
  }, "Duplicate connector target");

export const runnerConnectorRuntimeWakeSchema = runnerActiveInputSchema
  .extend({ targets })
  .refine((batch) => {
    return (
      batch.runIds.length * batch.targets.length <=
      RUNNER_CONTROL_MAX_TARGET_PAIRS
    );
  }, "Too many Run and target pairs");

// Local admission only. A missing registration is an idempotent no-op.
export const runnerControlResultSchema = object({
  unresolvedRunIds: runIds,
}).strict();
