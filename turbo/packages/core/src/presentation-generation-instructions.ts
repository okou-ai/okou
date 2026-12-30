import { artifactPreviewInstructions } from "./artifact-preview-instructions";
import type { PresentationOutputFormat } from "./presentation-output-format";

export const FREE_PRESENTATION_SLIDE_LIMIT = 12;
export const PRESENTATION_SLIDE_LIMIT_ENV =
  "OKOU_FREE_PRESENTATION_SLIDE_LIMIT";
export const PRESENTATION_PAYWALL_RUN_PARAM = "presentationPaywallRun";

export const FREE_PRESENTATION_SLIDE_INSTRUCTION = `- This workspace is on the free plan. Before planning, creating, or expanding any presentation (HTML or PowerPoint), determine the intended output slide count from the conversation. A presentation may have at most ${FREE_PRESENTATION_SLIDE_LIMIT} slides, including title and appendix slides. If the user requests more, stop before authoring or launching generation, explain the limit, and ask whether they want a ${FREE_PRESENTATION_SLIDE_LIMIT}-slide version. Run \`okou upgrade pro --presentation-limit\` and include its exact link on its own line in the final response so Web Chat can open the upgrade dialog. Do not silently shorten an explicit larger request or retry with fewer slides. If the user did not request a count, plan an output within the limit. Counts referring to input material, examples, or questions about a deck are not requests for that many output slides.`;

export const PRESENTATION_DESIGN_INSTRUCTION = `## Slide design (only when creating or redesigning slides)

Read this guide once per deck. Follow the user's brief and any selected template.

Sum up the takeaway in one sentence. Give each slide one job, such as showing a gap or explaining a turning point. For live talks, show the evidence and let the speaker explain it. For standalone decks, include the conclusion and define key measures.

Find a visual idea in the material that draws people in on the cover and clarifies the hardest slide. Make abstract ideas visible through actions or relationships. Show scale by grouping parts into a whole. Use placement and connections to show sequence, cause, or containment.

Guide the eye from the main point to its evidence with size, contrast, and whitespace. Label items directly. Align comparable values side by side using the same units, periods, and baselines. Keep axes, positions, and color meanings consistent across comparisons. Vary layout or density when the question changes.

Use the existing preview to check focus, overlaps, and awkward line breaks, especially in Chinese. What does the graphic say without its title? Check that numbers, areas, and arrows support the same claims as the source. Deliver the finished deck without extra variants or a separate review pass.`;

const PRESENTATION_IMAGE_BATCH_INSTRUCTION =
  "- Image workflow: use supplied images first; when generated images are needed, write one outside-output TSV row per image (`asset-id<TAB>raw prompt[<TAB>size]`, with optional size chosen per image; omitted size uses the image model default), then `okou generate image-batch start <manifest.tsv> <state-dir>` once → author the deck while it runs → `okou generate image-batch wait <state-dir>` once before verification → read each returned `asset-id<TAB>URL-or-relative-path` from `<state-dir>/results.tsv`; private images are optimized WebP files under `<state-dir>/assets/` (ffmpeg required), so copy them into the output bundle and use relative paths with the original dimensions; never embed authenticated API URLs or expiring signatures; public URL results remain embeddable; with no manifest skip this workflow, keep its state outside the hosted output, let the command own generation settings/concurrency/retry, and never call `okou generate image` directly.";

export const PRESENTATION_STATIC_HTML_INSTRUCTION =
  "- Keep all slides and visible content in index.html; render the first slide without JavaScript, which may only enhance controls, themes, or animation.";

const PRESENTATION_FORMAT_INSTRUCTION =
  "- New presentation format: the current message's explicit format (including its selected template format) wins, then this input's frozen presentation default (unset when no Presentation Output Preference block accompanies this input), then HTML. A resolved package format is not itself an explicit user choice. A default does not request a presentation or change other artifact types. Do not query or update preferences, or infer a default from history or Memory. With no selected template, use `okou generate presentation --format <html|pptx> --prompt \"<user request>\"` for the resolved format. Use the matching format of a selected built-in style before pulling or authoring. Only after delivering a new presentation whose format was chosen by the saved default, end with one short sentence naming that default (PowerPoint or web slides) and offering the other format or changing the format in the presentation composer.";

export const PRESENTATION_DELIVERY_INSTRUCTION = [
  PRESENTATION_FORMAT_INSTRUCTION,
  "- Presentation slide count: use the user's requested count or range; otherwise use 8 slides. Auto means choose based on the content.",
  "- Presentation delivery: use a selected native PPTX package's native authoring and verification workflow, not HTML conversion. Built-in HTML-only templates are always authored and delivered as HTML (web slides) first rather than auto-converted to PPTX; when the user's saved default or request was PPTX, deliver the hosted HTML deck and end with one short sentence noting that this template only supports HTML (web slides) and asking whether they want to convert it to PPTX. Report unavailable or failed output instead of silently changing format or style. An existing HTML deck requires an explicit conversion request or confirmation; a default alone does not request its conversion. Deliver one format unless the user requests multiple formats.",
  "- HTML-to-PPTX conversion verification: whenever converting an HTML deck to PPTX after explicit user request or confirmation, do not rely on CLI conversion alone. Prepare a fully expanded static HTML state if the deck has step-by-step reveals (such as `?view=all`), run `okou presentation convert --input <html-or-url> --out deck.pptx --verify --json`, inspect the JSON diagnostics (`verify`, `unsupported`, `layout`), render `okou presentation screenshot --input deck.pptx --out <preview-dir>`, and visually compare every slide with the source HTML to confirm conversion succeeded. Repair layout, font, clipping, or visual issues and re-verify before uploading the `.pptx`; report unresolved failures or limitations instead of delivering an unverified file.",
].join("\n");

/** One input's frozen default; an active input restates it only when it changes. */
export function presentationPreferencePrompt(
  format: PresentationOutputFormat | null,
): string {
  const label =
    format === null
      ? "unset"
      : format === "pptx"
        ? "PPTX (PowerPoint)"
        : "HTML (web slides)";
  return `# Presentation Output Preference\nThis input's saved default: ${label}.`;
}

/** The Run input's frozen default, supplied with the Run's first input. */
export function presentationPreferenceSystemPrompt(
  format: PresentationOutputFormat | null,
): string {
  return `${presentationPreferencePrompt(format)} Later inputs in this Run restate it only when it changes.`;
}

export function presentationImageInstructions(
  imageGenerationEnabled: boolean,
): readonly string[] {
  return imageGenerationEnabled ? [PRESENTATION_IMAGE_BATCH_INSTRUCTION] : [];
}

export function presentationDeliveryInstructions(
  options: {
    readonly outputFormat?: PresentationOutputFormat;
    readonly authoringFormat?: PresentationOutputFormat;
    readonly hostCommand?: string;
  } = {},
): readonly string[] {
  const hostCommand =
    options.hostCommand ??
    'okou host <output-dir> --site <slug> --title "<presentation title>" --artifact-kind presentation-html --preview ./generated/previews/cover.png --json';
  if (options.outputFormat === "pptx" && options.authoringFormat === "html") {
    return [
      "- This built-in template only supports HTML (web slides), while the user's preference or request is PPTX. Author, verify, and deliver it as HTML first; do not auto-convert it to PPTX in this turn.",
      ...artifactPreviewInstructions(),
      `- For HTML delivery, host the finished deck: ${hostCommand}`,
      "- Return the exact URL printed by the host command.",
      "- End with one short sentence noting that this template is delivered as web slides (HTML) and asking whether the user would like to convert it to PPTX. Do not append the generic saved-default format-switch footer.",
      "- Only if the user confirms conversion to PPTX: prepare a fully expanded static HTML state if the deck uses step-by-step reveals (such as `?view=all`), convert with `okou presentation convert --input <output-dir>/index.html --out deck.pptx --verify --json`, inspect the JSON diagnostics (`verify`, `unsupported`, `layout`), render `okou presentation screenshot --input deck.pptx --out <preview-dir>`, and visually compare every slide with the source HTML to verify conversion succeeded. Fix any layout, font, clipping, or visual issues and re-verify before uploading the `.pptx`; report unresolved failures or limitations instead of delivering an unverified file.",
    ];
  }
  if (options.outputFormat === "pptx") {
    return [
      "- Author an editable native PPTX directly with the selected package; do not author HTML first or convert an HTML deck.",
      "- Follow the package's PowerPoint export and verification workflow, then render and inspect its slide images before delivery.",
      "- Deliver the final .pptx with this integration's upload-file command. Do not host an HTML deck instead.",
      "- Return the exact URL printed by the file delivery command.",
    ];
  }
  return [
    ...artifactPreviewInstructions(),
    `- For HTML delivery, host the finished deck: ${hostCommand}`,
    "- Return the exact URL printed by the selected delivery command.",
  ];
}
