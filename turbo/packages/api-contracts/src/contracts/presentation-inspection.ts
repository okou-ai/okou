import { boolean, object, type infer as Infer } from "zod";

/** Presence on any referenced slide, not script coverage or presentation quality. */
export const presentationInspectionSchema = object({
  hasSpeakerNotes: boolean(),
  hasElementAnimations: boolean(),
});
export type PresentationInspection = Infer<typeof presentationInspectionSchema>;
