import { literal, object, string, type infer as zInfer } from "zod";

export const customConnectorNetworkIntentSchema = object({
  kind: literal("direct"),
}).strict();

export type CustomConnectorNetworkIntent = zInfer<
  typeof customConnectorNetworkIntentSchema
>;

export const customConnectorNetworkRequestSchema = object({
  method: string().min(1).max(32),
  url: string().min(1).max(65_536),
  intent: customConnectorNetworkIntentSchema,
}).strict();
