import { InvalidArgumentError } from "commander";
import { artifactTitleSchema } from "@okouai/api-contracts/validators/artifact-catalog";

export function parseArtifactTitle(input: string): string {
  const parsed = artifactTitleSchema.safeParse(input);
  if (!parsed.success) {
    throw new InvalidArgumentError(
      "Use a non-empty artifact title up to 200 characters.",
    );
  }
  return parsed.data;
}

const imagePresentation =
  'When images are the deliverable or the user wants a visual comparison, prefer previewMarkdownBlock. Put each preview in its own paragraph separated by blank lines, keeping the size title. Avoid rows of numbered links such as 1 · 2 · 3. For supporting references in sentences or lists, use inlineMarkdownLink with descriptive labels. Show each image once. In Okou chat, for side-by-side comparisons mark each preview title as `image_grid WxH`. For a list with one example per explanation, write each item as a separate paragraph like `![Short title](<url> "image_list WxH") Plain text description.` Use actual dimensions or omit the space and WxH when unknown. Keep regular previews for browsing.';

const artifactContext =
  "inlineMarkdownLink remains a link in normal prose. previewMarkdownBlock displays a standalone preview when placed in its own Markdown paragraph, with a blank line before and after it, outside code fences. Both forms reference the same artifact. Including both creates two user-facing references.";

export const ARTIFACT_PRESENTATION_CONTEXT =
  artifactContext + " " + imagePresentation;

function escapeMarkdownLabel(label: string): string {
  return label
    .trim()
    .replace(/\s+/gu, " ")
    .replace(/\\/gu, String.raw`\\`)
    .replace(/\[/gu, String.raw`\[`)
    .replace(/\]/gu, String.raw`\]`);
}

export function createArtifactPresentation(
  label: string,
  url: string,
  usageContext?: string,
  imageSize?: string,
  isImage = Boolean(imageSize),
) {
  const escapedLabel = escapeMarkdownLabel(label);
  // CommonMark titles carry intrinsic dimensions without changing the destination.
  const sizeTitle =
    imageSize && /^[1-9]\d{0,6}x[1-9]\d{0,6}$/u.test(imageSize)
      ? ` "${imageSize}"`
      : "";
  const sizeContext =
    sizeTitle &&
    "Keep the size title when relabeling the image so chat can reserve its space.";
  const json = {
    inlineMarkdownLink: `[${escapedLabel}](<${url}>)`,
    previewMarkdownBlock: `![${escapedLabel}](<${url}>${sizeTitle})`,
    artifactPresentationContext: [
      usageContext,
      sizeContext,
      isImage ? ARTIFACT_PRESENTATION_CONTEXT : artifactContext,
    ]
      .filter(Boolean)
      .join(" "),
  };
  const text = [
    "Artifact presentation context:",
    "",
    "Inline Markdown link:",
    json.inlineMarkdownLink,
    "This form remains a link in normal prose.",
    "",
    "Rich preview Markdown:",
    "",
    json.previewMarkdownBlock,
    "",
    "The rich-preview form is displayed as a standalone preview when it occupies its own Markdown paragraph, with a blank line before and after it, and is outside a code fence.",
    "",
    "Both forms reference the same artifact. Including both in one response creates two user-facing references.",
    ...(isImage ? [imagePresentation] : []),
    ...(sizeContext ? [sizeContext] : []),
    ...(usageContext ? [usageContext] : []),
  ].join("\n");
  return { json, text };
}
