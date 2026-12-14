import {
  discriminatedUnion,
  int,
  uuid,
  literal,
  object,
  string,
  type infer as zInfer,
} from "zod";

export const customConnectorNetworkAdmissionSchema = object({
  kind: literal("direct"),
}).strict();

// Pinned runners can still send the old request shape. Decode it only to
// refuse it explicitly at the webhook, never as a direct request.
export const customConnectorNetworkIntentSchema = discriminatedUnion("kind", [
  customConnectorNetworkAdmissionSchema,
  object({
    kind: literal("cloudflare_access"),
    configId: uuid(),
    generation: int().positive().max(2_147_483_647),
  }).strict(),
]);
export type CustomConnectorNetworkIntent = zInfer<
  typeof customConnectorNetworkIntentSchema
>;

export type CustomConnectorNetworkAdmission = zInfer<
  typeof customConnectorNetworkAdmissionSchema
>;

export const customConnectorNetworkRequestSchema = object({
  method: string().min(1).max(32),
  url: string().min(1).max(65_536),
  intent: customConnectorNetworkIntentSchema,
}).strict();
