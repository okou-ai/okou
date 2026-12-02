import { number, object, type infer as Infer } from "zod";

/** Counts describe package content, not the quality or completeness of a script. */
export const presentationInspectionSchema = object({
  slideCount: number().int().positive(),
  slidesWithNotes: number().int().nonnegative(),
  slidesWithElementAnimations: number().int().nonnegative(),
  slidesWithTransitions: number().int().nonnegative(),
});
export type PresentationInspection = Infer<typeof presentationInspectionSchema>;
