import {
  array,
  discriminatedUnion,
  enum as zEnum,
  literal,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { artifactUrlSchema } from "../validators/artifact-references";

export const PRESENTATION_DELIVERY_ACTIONS = [
  "animation",
  "notes",
  "video",
] as const;
export const presentationDeliveryActionSchema = zEnum(
  PRESENTATION_DELIVERY_ACTIONS,
);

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

export type PresentationOutput = zInfer<typeof presentationOutputSchema>;

export const presentationDeliveryContentSchema = object({
  version: literal(1),
  followups: array(literal(null)).length(0),
  presentation: object({
    fileId: uuid(),
    filename: string(),
    url: artifactUrlSchema,
    completedActions: array(presentationDeliveryActionSchema),
    sourceEventId: uuid().optional(),
  }),
});

export type PresentationDelivery = zInfer<
  typeof presentationDeliveryContentSchema
>["presentation"];

export function parsePresentationDelivery(
  content: string | null,
): PresentationDelivery | null {
  if (content === null) {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(content);
    const result = presentationDeliveryContentSchema.safeParse(parsed);
    return result.success ? result.data.presentation : null;
  } catch (error) {
    if (error instanceof SyntaxError) {
      return null;
    }
    throw error;
  }
}
