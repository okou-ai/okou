import {
  discriminatedUnion,
  enum as zEnum,
  literal,
  object,
  uuid,
  type infer as zInfer,
} from "zod";

const PRESENTATION_DELIVERY_ACTIONS = ["animation", "notes", "video"] as const;
const presentationDeliveryActionSchema = zEnum(PRESENTATION_DELIVERY_ACTIONS);

export type PresentationDeliveryAction = zInfer<
  typeof presentationDeliveryActionSchema
>;

export const presentationOutputSchema = discriminatedUnion("kind", [
  object({ kind: literal("deck") }),
  object({
    kind: literal("action"),
    action: presentationDeliveryActionSchema,
    sourceEventId: uuid(),
  }),
]);
