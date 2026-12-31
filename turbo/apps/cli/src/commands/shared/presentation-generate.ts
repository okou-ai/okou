import { Command, InvalidArgumentError, Option } from "commander";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { getPlatformOrigin } from "../../lib/platform-url";
import { presentationPlanUpgradeUrl } from "./billing-links";
import { dispatchGenerate } from "../generate/lib/dispatch";
import { isPaidToolEnabled } from "../../lib/command/paid-tools";
import {
  buildPresentationRunbookInstructionLines,
  findPresentationRunbookPackage,
  listPresentationRunbookPackages,
} from "@okouai/core/resource-registry";
import {
  PRESENTATION_OUTPUT_FORMATS,
  type PresentationOutputFormat,
} from "@okouai/core/presentation-output-format";
import {
  FREE_PRESENTATION_SLIDE_INSTRUCTION,
  FREE_PRESENTATION_SLIDE_LIMIT,
  PRESENTATION_SLIDE_LIMIT_ENV,
  PRESENTATION_DELIVERY_INSTRUCTION,
  presentationImageInstructions,
  PRESENTATION_STATIC_HTML_INSTRUCTION,
  presentationDeliveryInstructions,
} from "@okouai/core/presentation-generation-instructions";
import { canonicalizeRegistryId } from "./resource-listing";
import { hostedSiteVisibilityInstructions } from "../../lib/host/visibility";
import { hostedSiteDeliveryInstructions } from "../../lib/host/delivery";
import {
  createArtifactVisibilityOption,
  type ArtifactVisibility,
} from "./artifact-visibility";

const FORMAT_PARAMETER_GUIDANCE =
  "The CLI output format is the requested delivery format, not proof of an explicit user choice. Resolve the format from the current input before authoring; if it differs, pass the resolved format with --format. Do not query or update saved preferences.";

const TEMPLATE_SELECTION_GUIDANCE =
  "If the user asks for a deck without a template, skip template selection and package downloads. Design it from scratch in the requested format. Otherwise, use the requested template or read the source and choose a built-in template by tone, audience fit, and visual preferences.";

type PresentationRunbookPackage = ReturnType<
  typeof listPresentationRunbookPackages
>[number];

interface PresentationOptions {
  format: PresentationOutputFormat;
  prompt?: string;
  slides?: number;
  title?: string;
  siteSlug?: string;
  template?: string;
  visibility?: ArtifactVisibility;
}

function parseSlideCount(value: string): number {
  const slideCount = Number(value);
  if (!Number.isInteger(slideCount)) {
    throw new InvalidArgumentError("slides must be an integer");
  }
  if (slideCount < 4 || slideCount > 20) {
    throw new InvalidArgumentError("slides must be between 4 and 20");
  }
  return slideCount;
}

function unknownTemplateError(
  id: string,
  outputFormat: PresentationOutputFormat,
): Error {
  const templates = listPresentationRunbookPackages(outputFormat);
  const message = [
    `Unknown template for ${outputFormat.toUpperCase()} presentation: ${id}`,
    "",
    `Available templates for ${outputFormat.toUpperCase()} presentation:`,
    formatPresentationTemplateListing(templates),
    "",
    "Example:",
    `  okou generate presentation --format ${outputFormat} --template ${
      templates[0]?.templateId ?? "<template-id>"
    } --prompt "..."`,
  ].join("\n");
  return new Error(message);
}

function formatPresentationTemplateListing(
  templates: readonly PresentationRunbookPackage[],
): string {
  if (templates.length === 0) {
    return "  (no presentation templates registered)";
  }
  return templates
    .map((template) => {
      return `  ${template.templateId}\n    ${template.description}\n    Package: ${template.resourceId}`;
    })
    .join("\n\n");
}

export function createPresentationGenerateCommand(): Command {
  return new Command()
    .name("presentation")
    .description("Generate an HTML or PPTX presentation from a prompt")
    .option(
      "--prompt <text>",
      "Presentation prompt; can also be piped via stdin",
    )
    .option("--site-slug <slug>", "Hosted HTML site slug override")
    .option("--title <text>", "Requested deck title")
    .addOption(
      new Option("--format <format>", "Final delivery format")
        .choices(PRESENTATION_OUTPUT_FORMATS)
        .default("html"),
    )
    .addOption(createArtifactVisibilityOption())
    .option(
      "--template <id>",
      "Presentation style id for the requested format (see Templates below). Accepts either 'html-ppt-playful-launch' or 'template:html-ppt-playful-launch'.",
    )
    .option("--slides <count>", "Slide count: 4-20", parseSlideCount)
    .addHelpText("after", ({ command }) => {
      const { format } = command.opts<PresentationOptions>();
      const templates = listPresentationRunbookPackages(format);
      return `
Examples:
  Generate HTML:         okou generate presentation --prompt "A strategy deck for reducing support volume"
  Generate native PPTX:  okou generate presentation --format pptx --prompt "A strategy deck for reducing support volume"
  Pipe prompt:           cat brief.txt | okou generate presentation
  Pick slide count:      okou generate presentation --slides 10 --prompt "A product launch narrative"
  Custom site slug:      okou generate presentation --site-slug api-migration-plan --prompt "API migration plan"
  Show choices:          okou generate presentation

Output:
  Prints a source-selection packet for the current agent.

Notes:
  - Authenticates via OKOU_TOKEN
  - ${TEMPLATE_SELECTION_GUIDANCE}
  - --format selects the delivery format; HTML is the default
  - For --format html, author and check HTML, then deliver it with okou host
  - For --format pptx, use native PPTX when available. With an explicitly selected HTML-only built-in template, author and host HTML first and ask whether to convert it to PPTX; on confirmation, convert with okou presentation convert and visually verify rendered slides with okou presentation screenshot before uploading.
  - Deliver one format unless the user requests multiple formats
  - Use --format pptx --help to see the native PPTX package catalog

## Slide design (only when creating or redesigning slides)

Read this guide once per deck. Follow the user's brief and any selected template.

Sum up the takeaway in one sentence. Give each slide one job, such as showing a gap or explaining a turning point. For live talks, show the evidence and let the speaker explain it. For standalone decks, include the conclusion and define key measures.

Find a visual idea in the material that draws people in on the cover and clarifies the hardest slide. Make abstract ideas visible through actions or relationships. Show scale by grouping parts into a whole. Use placement and connections to show sequence, cause, or containment.

Guide the eye from the main point to its evidence with size, contrast, and whitespace. Label items directly. Align comparable values side by side using the same units, periods, and baselines. Keep axes, positions, and color meanings consistent across comparisons. Vary layout or density when the question changes.

Use the existing preview to check focus, overlaps, and awkward line breaks, especially in Chinese. What does the graphic say without its title? Check that numbers, areas, and arrows support the same claims as the source. Deliver the finished deck without extra variants or a separate review pass.

Delivery:
${PRESENTATION_DELIVERY_INSTRUCTION}

Templates (presentation, ${format}):
${formatPresentationTemplateListing(templates)}`;
    })
    .action(
      withErrorHandler(async (options: PresentationOptions) => {
        const limited =
          process.env[PRESENTATION_SLIDE_LIMIT_ENV] ===
          String(FREE_PRESENTATION_SLIDE_LIMIT);
        if (
          limited &&
          options.slides !== undefined &&
          options.slides > FREE_PRESENTATION_SLIDE_LIMIT
        ) {
          throw new Error(
            `Free workspaces can generate up to ${FREE_PRESENTATION_SLIDE_LIMIT} slides. ${presentationPlanUpgradeUrl(await getPlatformOrigin())}`,
          );
        }
        const dispatch = await dispatchGenerate({
          generationType: "presentation",
          prompt: options.prompt,
        });
        if (dispatch.outcome === "handled") return;
        const prompt = dispatch.prompt;
        const outputFormat = options.format;
        const slideCountInstructions = [
          ...(limited ? [FREE_PRESENTATION_SLIDE_INSTRUCTION] : []),
          ...(options.slides === undefined
            ? []
            : [`- Requested slide count: ${options.slides}`]),
        ];
        const resourceDir =
          outputFormat === "pptx"
            ? "./generated/resources/pptx"
            : "./generated/resources";
        const visibilityFlag =
          options.visibility === undefined
            ? ""
            : ` --visibility ${options.visibility}`;
        const displayTitle = options.title
          ? `'${options.title.replaceAll("'", "'\\''")}'`
          : '"<presentation title>"';
        const hostCommand =
          outputFormat === "html"
            ? `okou host <output-dir> --site ${options.siteSlug ?? "<slug>"} --title ${displayTitle} --artifact-kind presentation-html${visibilityFlag} --preview ./generated/previews/cover.png --json`
            : undefined;
        const deliveryInstructions = [
          ...(outputFormat === "html"
            ? [`- For hosted HTML delivery: ${hostedSiteDeliveryInstructions}`]
            : []),
          options.visibility === undefined
            ? outputFormat === "html"
              ? `- Uploaded and generated files default to only-me. ${hostedSiteVisibilityInstructions}`
              : "- Uploaded and generated files default to only-me."
            : `- Deliver the final deck with ${options.visibility} visibility.`,
          "- Keep supporting generated media at its default visibility and bundle local copies. The selected visibility applies to the final deck; do not make supporting media public separately.",
          `- For file delivery, use \`okou web upload-file -f ${outputFormat === "pptx" ? "<deck.pptx>" : "<file>"}${visibilityFlag}\`.`,
        ];

        if (options.template !== undefined) {
          const canonical = canonicalizeRegistryId(
            "template",
            options.template,
          );
          const template = findPresentationRunbookPackage(
            canonical,
            outputFormat,
          );
          if (!template) {
            throw unknownTemplateError(options.template, outputFormat);
          }
          console.log(
            [
              "# Presentation Generation (template)",
              "",
              `Requested output format: ${outputFormat}`,
              FORMAT_PARAMETER_GUIDANCE,
              ...slideCountInstructions,
              PRESENTATION_DELIVERY_INSTRUCTION,
              "",
              ...buildPresentationRunbookInstructionLines({
                runbookPackage: template,
                colorSystemToken: template.defaultColorSystem,
                imageGenerationEnabled: isPaidToolEnabled("image-generation"),
                hostCommand,
              }),
              ...deliveryInstructions,
              "",
              `User request: ${prompt}`,
            ].join("\n"),
          );
          return;
        }

        console.log(
          [
            "# Okou generate presentation",
            "",
            TEMPLATE_SELECTION_GUIDANCE,
            "",
            "## User Prompt",
            prompt,
            "",
            "## Requested Parameters",
            `- Requested output format: ${outputFormat}`,
            `- ${FORMAT_PARAMETER_GUIDANCE}`,
            ...slideCountInstructions,
            PRESENTATION_DELIVERY_INSTRUCTION,
            `- Requested deck title: ${options.title ?? "not specified"}`,
            "",
            "## Understand the Task and Source",
            "- Before choosing a template or planning slides, read the user's request and supplied source text and inspect important charts and images. Reuse source understanding already available in this conversation.",
            "- Identify the audience, intended outcome, essential evidence, desired tone and visual preferences. Preserve the requested page count, language, brand requirements and output format.",
            "- Distinguish content sources from visual references and explicitly required templates. An uploaded PDF is not automatically a style reference; its file type or topic alone does not determine the template.",
            "",
            "## When Using a Template",
            "- Honor an explicitly selected or named template. When revising an existing deck, retain its established style unless the user asks to change it.",
            "- Otherwise choose one template from the catalog based only on tone, audience fit, and visual preferences. All templates support the same content capabilities; do not rank them by charts, tables, diagrams, images, language, fonts, or content capacity.",
            "- The scenarios in each description are examples, not subject restrictions. The same source may suit different templates for different audiences or purposes; do not select by template name alone.",
            "- When visual preferences are unspecified, choose a broadly suitable, understated style consistent with the audience and context.",
            "- Keep the choice internal: do not announce the selected template or ask the user to choose or confirm one. Proceed with generation.",
            "",
            "## Built-in Template Catalog",
            ...listPresentationRunbookPackages(outputFormat).map((template) => {
              return [
                `### ${template.name} (${template.templateId})`,
                template.description,
                `Package: ${template.resourceId}; default color system: ${template.defaultColorSystem}`,
                "",
              ].join("\n");
            }),
            "## Use the Selected Template",
            `- Pull only the selected package once: \`okou resource pull <Package from the catalog> --dir ${resourceDir}\`.`,
            "- Read SKILL.md in the source directory printed by the pull command fully, then read the workflow instructions it references. Follow that package's authoring, layout and verification workflow, using its listed default color system unless the request specifies another supported palette.",
            "- Use the source understanding above in the selected workflow; do not restart source preparation unnecessarily. Preserve the requested slide count and substantive content rather than copying the reference deck's sample story, wording, metrics, imagery or page count.",
            "",
            "## Author the Slides",
            outputFormat === "html"
              ? PRESENTATION_STATIC_HTML_INSTRUCTION
              : "- Author an editable native PPTX. If a selected package is unavailable, report the failure instead of substituting an HTML package.",
            ...presentationImageInstructions(
              isPaidToolEnabled("image-generation"),
            ),
            "",
            "## Delivery",
            ...presentationDeliveryInstructions({
              outputFormat,
              hostCommand,
            }),
            ...deliveryInstructions,
          ].join("\n"),
        );
      }),
    );
}
