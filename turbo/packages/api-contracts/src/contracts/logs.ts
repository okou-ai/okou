import { type infer as zInfer } from "zod";

import {
  activityDetailSchema,
  logStatusSchema,
  triggerSourceSchema,
} from "../validators/logs";

export { triggerSourceSchema } from "../validators/logs";

export type TriggerSource = zInfer<typeof triggerSourceSchema>;

/**
 * Log detail schema (used by offline log inspection)
 */
const logDetailSchema = activityDetailSchema;

// Schema exports for reuse
export { logStatusSchema, logDetailSchema };

// Inferred type exports
export type LogStatus = zInfer<typeof logStatusSchema>;
export type LogDetail = zInfer<typeof logDetailSchema>;
