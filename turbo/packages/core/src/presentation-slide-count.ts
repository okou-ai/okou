export const PRESENTATION_SLIDE_COUNTS = [
  "auto",
  "4-8",
  "8-12",
  "12-16",
  "16-20",
  "20-24",
] as const;

export type PresentationSlideCount = (typeof PRESENTATION_SLIDE_COUNTS)[number];

export function presentationSlideCountLabel(
  slideCount: PresentationSlideCount,
): string {
  return slideCount === "auto"
    ? "Auto (choose the number of slides based on the content)"
    : slideCount;
}

/** Keep the accepted message representation readable by existing API versions. */
export function presentationSlideCountAdditionalInfo(
  slideCount: PresentationSlideCount,
): string {
  return [
    "# Presentation Generation Defaults",
    "The user set these for presentations generated in this run:",
    `- Slide count: ${presentationSlideCountLabel(slideCount)}`,
    "Where this run's message asks for a different slide count, the message wins.",
  ].join("\n");
}
