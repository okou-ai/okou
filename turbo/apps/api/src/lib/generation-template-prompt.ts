import { findSocialImage } from "@okouai/core/social-image-templates";
import { findDocumentTemplateItem } from "@okouai/core/document-template-items";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import {
  buildPresentationRunbookInstructionLines,
  findImageStyle,
  findPresentationRunbookPackage,
  findWebsiteTemplatePackage,
  resolvePresentationRunbookColorToken,
  type PresentationRunbookPackage,
  type WebsiteTemplatePackage,
} from "@okouai/core/resource-registry";
import {
  findWebsiteTemplateItem,
  type WebsiteTemplateItem,
} from "@okouai/core/website-template-items";
import { findWorkflowTemplateItem } from "@okouai/core/workflow-template-items";
import {
  isUserPresentationTemplateId,
  parseUserPresentationTemplateId,
  userPresentationTemplateDirectory,
} from "@okouai/core/presentation-template-selection";
import {
  presentationImageInstructions,
  PRESENTATION_STATIC_HTML_INSTRUCTION,
  presentationDeliveryInstructions,
} from "@okouai/core/presentation-generation-instructions";
import { artifactPreviewInstructions } from "@okouai/core/artifact-preview-instructions";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { websiteImageInstructions } from "@okouai/core/website-generation-instructions";
import { generationTemplateKind } from "@okouai/core/generation-template-kind";
import { userTemplateDirectory } from "@okouai/core/user-template-selection";
import type { MountedUserTemplate } from "../signals/services/user-template-data.service";

interface PresentationGenerationTemplateInput {
  readonly type: "presentation";
  readonly selection: {
    readonly templateId: string;
    readonly outputFormat?: PresentationOutputFormat;
    readonly colorSystemId?: string;
    readonly previewUrl?: string;
  };
}

/**
 * Video, avatar, and Intro Video selections written before those products were
 * retired. `chat_events` is append-only, so the contract keeps both arms
 * readable; `projectUserMessage` drops them so no prompt builder sees one.
 */
type RetiredGenerationTemplate = Extract<
  GenerationTemplateRequest,
  { readonly type: "video" | "intro-video" }
>;

export type LiveGenerationTemplate = Exclude<
  GenerationTemplateRequest,
  RetiredGenerationTemplate
>;

interface IllustrationGenerationTemplateInput {
  readonly type: "illustration";
  readonly selection: {
    readonly illustrationStyleId: string;
  };
}

interface WorkflowGenerationTemplateInput {
  readonly type: "workflow";
  readonly selection: {
    readonly workflowTemplateId: string;
  };
}

interface WebsiteGenerationTemplateInput {
  readonly type: "website";
  readonly selection: {
    readonly websiteTemplateId: string;
  };
}

interface CustomGenerationTemplateInput {
  readonly type: "custom";
  readonly selection: { readonly userTemplateId: string };
}

interface DocumentGenerationTemplateInput {
  readonly type: "document";
  readonly selection: { readonly documentTemplateId: string };
}

type GenerationTemplateInput =
  | DocumentGenerationTemplateInput
  | CustomGenerationTemplateInput
  | PresentationGenerationTemplateInput
  | IllustrationGenerationTemplateInput
  | WorkflowGenerationTemplateInput
  | WebsiteGenerationTemplateInput;

type GenerationTemplatePromptResult =
  | {
      readonly status: "resolved";
      readonly prompt: string;
    }
  | {
      readonly status: "invalid";
      readonly message: string;
    };

type GenerationTemplateGuidanceResult =
  | { readonly status: "resolved"; readonly render: () => string }
  | Extract<GenerationTemplatePromptResult, { readonly status: "invalid" }>;

/**
 * What a caller must tell the prompt builder about the run it is building for.
 *
 * `mountedUserPresentationTemplateIds` is the set of private template row ids
 * whose packages that run will actually carry. Guidance for a private template
 * is emitted only for an id in this set, so a prompt can never name a package
 * the run does not mount. Callers that cannot mount anything — a prompt
 * steered into an already-running run, whose volumes were fixed at creation —
 * leave it empty and lose the guidance rather than point at nothing.
 */
interface GenerationTemplatePromptOptions {
  readonly includeManagedImageInstructions?: boolean;
  readonly mountedUserPresentationTemplateIds?: readonly string[];
  /**
   * The custom templates this run will carry, each with the kind its row says
   * it is. Same rule as the presentation ids above: guidance is emitted only
   * for a template the run mounts. The kind comes from the row rather than the
   * selection, so a caller cannot ask for a document's instructions and be
   * handed a deck's package.
   */
  readonly mountedUserTemplates?: readonly MountedUserTemplate[];
}

export function buildGenerationTemplatePrompt(
  generationTemplate: GenerationTemplateInput | null | undefined,
  options: GenerationTemplatePromptOptions = {},
): GenerationTemplatePromptResult {
  const guidance = resolveGenerationTemplateGuidance(
    generationTemplate,
    options,
  );
  return guidance.status === "invalid"
    ? guidance
    : { status: "resolved", prompt: guidance.render() };
}

function resolveGenerationTemplateGuidance(
  generationTemplate: GenerationTemplateInput | null | undefined,
  options: GenerationTemplatePromptOptions,
): GenerationTemplateGuidanceResult {
  if (!generationTemplate) {
    return {
      status: "resolved",
      render: () => {
        return "";
      },
    };
  }
  const imageGenerationEnabled =
    options.includeManagedImageInstructions !== false;

  if (generationTemplate.type === "illustration") {
    return buildIllustrationGenerationTemplatePrompt(
      generationTemplate,
      imageGenerationEnabled,
    );
  }
  if (generationTemplate.type === "workflow") {
    return buildWorkflowGenerationTemplatePrompt(generationTemplate);
  }
  if (generationTemplate.type === "document") {
    return buildDocumentGenerationTemplatePrompt(generationTemplate);
  }
  if (generationTemplate.type === "website") {
    return buildWebsiteGenerationTemplatePrompt(
      generationTemplate,
      imageGenerationEnabled,
    );
  }
  if (generationTemplate.type === "custom") {
    return buildCustomGenerationTemplatePrompt(
      generationTemplate,
      options.mountedUserTemplates ?? [],
    );
  }

  return buildPresentationGenerationTemplatePrompt(
    generationTemplate,
    options.mountedUserPresentationTemplateIds ?? [],
    imageGenerationEnabled,
  );
}

function stripGenerationTemplateContext(prompt: string): string {
  const lines = prompt.split("\n");
  if (lines[0] === "# Workflow Template Context") {
    return lines.slice(lines[1] === "" ? 2 : 1).join("\n");
  }
  if (lines[0] !== "# Artifact Template Context") {
    return prompt;
  }
  const framingEnd = lines.findIndex((line, index) => {
    return index > 1 && line === "";
  });
  return lines.slice(framingEnd + 1).join("\n");
}

export function isRetiredGenerationTemplate(
  generationTemplate: GenerationTemplateRequest,
): generationTemplate is RetiredGenerationTemplate {
  return (
    generationTemplate.type === "video" ||
    generationTemplate.type === "intro-video"
  );
}

export function buildGenerationTemplatesPrompt(
  generationTemplates: readonly GenerationTemplateInput[],
  options: GenerationTemplatePromptOptions = {},
): GenerationTemplatePromptResult {
  const guidance = resolveGenerationTemplatesGuidance(
    generationTemplates,
    options,
  );
  return guidance.status === "invalid"
    ? guidance
    : { status: "resolved", prompt: guidance.render() };
}

/** Validate selections now; package-only consumers never render prompt text. */
export function resolveGenerationTemplatesGuidance(
  generationTemplates: readonly GenerationTemplateInput[],
  options: GenerationTemplatePromptOptions = {},
): GenerationTemplateGuidanceResult {
  if (generationTemplates.length === 0) {
    return {
      status: "resolved",
      render: () => {
        return "";
      },
    };
  }
  const details: (() => string)[] = [];
  for (const [index, generationTemplate] of generationTemplates.entries()) {
    const built = resolveGenerationTemplateGuidance(
      generationTemplate,
      options,
    );
    if (built.status === "invalid") {
      return built;
    }
    details.push(() => {
      return [
        `## Template #${index + 1} (${generationTemplateKind(generationTemplate)})`,
        "",
        stripGenerationTemplateContext(built.render()),
      ].join("\n");
    });
  }
  return {
    status: "resolved",
    render: () => {
      return [
        "# Inline Templates",
        "",
        "Match each numbered template marker in the current user message with the same numbered section below.",
        "- Apply each template only to the request around its marker.",
        "- A template is context, not a request by itself.",
        "",
        details
          .map((render) => {
            return render();
          })
          .join("\n\n"),
      ].join("\n");
    },
  };
}

function templateFraming(artifactNoun: string): readonly string[] {
  return [
    "# Artifact Template Context",
    "",
    `- The user deliberately selected this artifact template for this run — treat it as the default style whenever you produce ${artifactNoun} here.`,
    `- It does not force you to generate: the user's prompt decides the task, content, output format, and whether to produce an artifact at all. If a request isn't about producing ${artifactNoun}, just answer it normally.`,
    "- Other artifact templates, files, or attachments may also be present.",
    "",
  ];
}

function buildWorkflowGenerationTemplatePrompt(
  generationTemplate: WorkflowGenerationTemplateInput,
): GenerationTemplateGuidanceResult {
  const template = findWorkflowTemplateItem(
    generationTemplate.selection.workflowTemplateId,
  );
  if (!template) {
    return { status: "invalid", message: "Unknown workflow template" };
  }
  return {
    status: "resolved",
    render: () => {
      return template.promptGuidance;
    },
  };
}

/**
 * Guidance for a template the member's organization compiled itself.
 *
 * The package's own `SKILL.md` is the authority for how to use it, because
 * each reverse skill writes the one for what it produced: a deck's describes a
 * visual language, a document's names `reference.docx` and the pandoc
 * invocation that consumes it, an illustration's carries the locked frame and
 * the prompt template its dials fill in. So this prompt restates none of them
 * — it says where the package is and what the run is expected to come back
 * with.
 *
 * What the run is expected to come back with is the one thing SKILL.md cannot
 * settle, because it differs by kind and the framing sentence is built before
 * the package is read. Every kind names its own here rather than one being
 * what the others fall through to.
 */
function customTemplateArtifactNoun(kind: MountedUserTemplate["kind"]): string {
  switch (kind) {
    case "presentation": {
      return "a presentation";
    }
    case "document": {
      return "a document";
    }
    case "illustration": {
      return "an illustration";
    }
  }
}

function buildCustomGenerationTemplatePrompt(
  generationTemplate: CustomGenerationTemplateInput,
  mountedUserTemplates: readonly MountedUserTemplate[],
): GenerationTemplateGuidanceResult {
  const { userTemplateId } = generationTemplate.selection;
  const mounted = mountedUserTemplates.find((candidate) => {
    return candidate.templateId === userTemplateId;
  });
  // The guidance is worth nothing without the package it tells the agent to
  // read, so it is emitted only for a row this run actually mounts.
  if (!mounted) {
    return { status: "invalid", message: "Custom template not found" };
  }
  const directory = userTemplateDirectory(userTemplateId);
  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming(customTemplateArtifactNoun(mounted.kind)),
        `Selected custom template: one this workspace compiled from its own file, mounted at ./${directory}.`,
        "",
        `- Read ./${directory}/SKILL.md fully and follow only the files and assets it names for content, visual style, and content QA.`,
        "- Do not substitute a house style, a built-in template, or your own defaults for what it specifies.",
      ].join("\n");
    },
  };
}

function buildPresentationGenerationTemplatePrompt(
  generationTemplate: PresentationGenerationTemplateInput,
  mountedUserPresentationTemplateIds: readonly string[],
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  const { templateId } = generationTemplate.selection;
  if (isUserPresentationTemplateId(templateId)) {
    const rowId = parseUserPresentationTemplateId(templateId);
    if (rowId === undefined) {
      return { status: "invalid", message: "Malformed presentation template" };
    }
    // The guidance is worth nothing without the package it tells the agent to
    // read, so it is emitted only for a row this run actually mounts.
    if (!mountedUserPresentationTemplateIds.includes(rowId)) {
      return { status: "invalid", message: "Presentation template not found" };
    }
    return buildUserPresentationTemplatePrompt(rowId, imageGenerationEnabled);
  }
  // Presentation picker selections are valid only when they resolve to a
  // self-contained runbook package. The legacy multi-resource registry flow has
  // been retired, so ids without a runbook package are rejected.
  const runbookPackage = findPresentationRunbookPackage(
    templateId,
    generationTemplate.selection.outputFormat,
  );
  if (!runbookPackage) {
    return { status: "invalid", message: "Unknown generation template" };
  }
  return buildPresentationRunbookPrompt(
    generationTemplate,
    runbookPackage,
    imageGenerationEnabled,
  );
}

/**
 * Guidance for a deck the user imported.
 *
 * The package is mounted as an ordinary skill, so the prompt names the skill
 * rather than a path: the skills root differs per framework and the prompt is
 * built before a framework is chosen.
 *
 * The authoring rules are the point of the whole feature. The package
 * describes a visual language, not a renderer: there is no deck schema, no
 * layout id service, and no JSON-to-HTML compiler behind it, so an agent that
 * reaches for its usual intermediate representation produces something the
 * package cannot inform.
 */
function buildUserPresentationTemplatePrompt(
  rowId: string,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming("a presentation"),
        `Selected presentation template: the user's own imported deck, mounted at ./${userPresentationTemplateDirectory(rowId)}.`,
        "",
        "To produce the presentation:",
        `- Read ./${userPresentationTemplateDirectory(rowId)}/SKILL.md fully and follow only the files and assets it names.`,
        "- Author the finished deck directly as semantic HTML, CSS, and SVG for this request's content.",
        "- Do not produce slide JSON, read a `tokens.json`, call a layout-id API, or run a template-specific JSON-to-HTML renderer first. None of those exist for this package; the guidance describes a visual language, not a renderer.",
        "- Lay out live rows, columns, and text flow with CSS Grid or Flexbox. Absolute positioning is for backgrounds, fixed chrome, decoration, and intentional overlays.",
        "- Background images from the package are optional visual material. New text, charts, tables, labels, and diagrams stay live HTML or SVG so they reflow and stay legible.",
        ...presentationImageInstructions(imageGenerationEnabled),
        PRESENTATION_STATIC_HTML_INSTRUCTION,
        ...presentationDeliveryInstructions(),
      ].join("\n");
    },
  };
}

function buildPresentationRunbookPrompt(
  generationTemplate: PresentationGenerationTemplateInput,
  runbookPackage: PresentationRunbookPackage,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  const color = resolvePresentationRunbookColorToken(
    runbookPackage,
    generationTemplate.selection.colorSystemId,
  );
  if ("error" in color) {
    return {
      status: "invalid",
      message: "Unknown generation template color system",
    };
  }

  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming("a presentation"),
        ...buildPresentationRunbookInstructionLines({
          runbookPackage,
          colorSystemToken: color.token,
          imageGenerationEnabled,
        }),
      ].join("\n");
    },
  };
}

function buildWebsiteGenerationTemplatePrompt(
  generationTemplate: WebsiteGenerationTemplateInput,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  const item = findWebsiteTemplateItem(
    generationTemplate.selection.websiteTemplateId,
  );
  if (!item) {
    return { status: "invalid", message: "Unknown website template" };
  }

  const pkg = findWebsiteTemplatePackage(item.templateId);
  if (!pkg) {
    return { status: "invalid", message: "Unknown website template" };
  }

  return buildWebsiteTemplatePackagePrompt(item, pkg, imageGenerationEnabled);
}

function buildWebsiteTemplatePackagePrompt(
  item: WebsiteTemplateItem,
  pkg: WebsiteTemplatePackage,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  const packageDir = `./generated/resources/${pkg.slug}`;
  if (item.packageWorkflow === "skill") {
    return buildSkillWebsiteTemplatePackagePrompt(
      item,
      pkg,
      packageDir,
      imageGenerationEnabled,
    );
  }

  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming("a website"),
        "Selected website template:",
        "- Artifact type: website",
        `- Template: ${item.title} (${item.id})`,
        `- Template description: ${pkg.description}`,
        `- Template package id: ${pkg.templateId}`,
        `- Package resource: ${pkg.resourceId}`,
        `- Template archive SHA-256: ${pkg.source.archive.sha256}`,
        "",
        "When you produce a website from the user's request:",
        `- Pull the package: okou resource pull ${pkg.resourceId} --dir ./generated/resources`,
        `- Work from ${packageDir}. Read ${packageDir}/SKILL.md before authoring; it owns this package's contract.`,
        "- Assemble the page once with `node tools/compose.mjs <section-ids...>`, then author the composed index.html directly. The command refuses a second compose pass; bypassing that guard would discard authored work.",
        ...websiteImageInstructions(imageGenerationEnabled).map((line) => {
          return `- ${line}`;
        }),
        "- Repair every blocking failure from `bash checks/verify.sh index.html qa` until it prints QA_READY.",
        "- Stage once: `node tools/stage.mjs publish` writes the final clean ./publish directory before cover capture.",
        ...artifactPreviewInstructions({ outputDir: "./publish" }),
        '- Publish once: `okou host ./publish --site <slug> --title "<site title>" --preview ./generated/previews/cover.png --json`.',
        "- Check the deployed page with `bash checks/verify-published.sh <url>`; a local pass is not evidence about the deployment.",
        "- Use this built-in R2-backed package; do not substitute generic Open Design website templates for the selected template.",
        "- Return the hosted website URL and keep the generated static site as the final deliverable.",
      ].join("\n");
    },
  };
}

/**
 * Industry website packages carry their own content model, build, checks and
 * staging in SKILL.md, so the prompt defers to it instead of the Website
 * Studio compose/verify commands those packages do not ship.
 */
function buildSkillWebsiteTemplatePackagePrompt(
  item: WebsiteTemplateItem,
  pkg: WebsiteTemplatePackage,
  packageDir: string,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming("a website"),
        "Selected website template:",
        "- Artifact type: website",
        `- Template: ${item.title} (${item.id})`,
        `- Template description: ${pkg.description}`,
        `- Template package id: ${pkg.templateId}`,
        `- Package resource: ${pkg.resourceId}`,
        `- Template archive SHA-256: ${pkg.source.archive.sha256}`,
        "",
        "When you produce a website from the user's request:",
        `- Pull the package: okou resource pull ${pkg.resourceId} --dir ./generated/resources`,
        `- Work from ${packageDir}. Read ${packageDir}/SKILL.md before authoring and follow its steps for content, images, build, checks and staging; it owns this package's contract.`,
        ...websiteImageInstructions(imageGenerationEnabled).map((line) => {
          return `- ${line}`;
        }),
        "- Stage once with the package's `tools/stage.mjs` exactly as SKILL.md describes; the staged `publish` directory is the final bundle.",
        ...artifactPreviewInstructions({
          outputDir: "<staged publish directory>",
        }),
        '- Publish that staged directory once: `okou host <staged publish directory> --site <slug> --title "<site title>" --preview ./generated/previews/cover.png --json`.',
        "- Use this built-in R2-backed package; do not substitute generic Open Design website templates for the selected template.",
        "- Return the hosted website URL and keep the generated static site as the final deliverable.",
      ].join("\n");
    },
  };
}

function buildIllustrationGenerationTemplatePrompt(
  generationTemplate: IllustrationGenerationTemplateInput,
  imageGenerationEnabled: boolean,
): GenerationTemplateGuidanceResult {
  const social = findSocialImage(
    generationTemplate.selection.illustrationStyleId,
  );
  if (social) {
    const { design, format, url } = social;
    const size = `${format.width}x${format.height}`;
    return {
      status: "resolved",
      render: () => {
        return [
          ...templateFraming("a social media image"),
          `- Template: ${design.title}`,
          `- Placement: ${format.platform} ${format.placement.replaceAll(/([A-Z])/gu, " $1").toLowerCase()}, ${size} px`,
          `- Layout reference: ${url}`,
          "- Follow the reference composition, typography and visual hierarchy. Replace the example content, logos and claims with the user's brief.",
          ...(imageGenerationEnabled
            ? [
                `- Use okou generate image with --image-url ${url}. Use the closest supported aspect ratio, then lay out and export at exactly ${size} pixels. Verify dimensions and keep all text and subjects within the frame without stretching.`,
              ]
            : []),
        ].join("\n");
      },
    };
  }
  const imageStyle = findImageStyle(
    generationTemplate.selection.illustrationStyleId,
  );
  if (!imageStyle) {
    return { status: "invalid", message: "Unknown generation image style" };
  }
  const styleContext = () => {
    return [
      ...templateFraming("an illustration or image"),
      "Selected illustration style:",
      "- Artifact type: illustration",
      `- Style: ${imageStyle.name} (${imageStyle.id})`,
      `- Style description: ${imageStyle.description}`,
    ];
  };
  if (!imageGenerationEnabled) {
    return {
      status: "resolved",
      render: () => {
        return styleContext().join("\n");
      },
    };
  }
  const styleSource = `private R2 registry resource ${imageStyle.id}`;
  const compileCommand = `okou generate image --provider built-in --style ${imageStyle.id} --prompt "<user request>" --compile --style-source r2`;
  const sourceInstruction =
    "Follow the returned packet completely, including pulling the private R2 package and reading its extracted SKILL.md. If the R2 source is unavailable, stop without generating; do not fall back to GitHub.";

  return {
    status: "resolved",
    render: () => {
      return [
        ...styleContext(),
        `- Style source: ${styleSource}`,
        "",
        "When you produce an illustration or image from the user's request:",
        `- Run once: ${compileCommand}`,
        `- ${sourceInstruction}`,
        '- Then run `okou generate image --provider built-in --compiled-prompt "<compiled prompt>"` with the resolved compatible CLI options and required reference image URLs, without `--style`.',
        "- If a flag above no longer applies, run `okou generate image -h` to discover the current flags, models, providers, and styles.",
      ].join("\n");
    },
  };
}

function buildDocumentGenerationTemplatePrompt(
  selection: DocumentGenerationTemplateInput,
): GenerationTemplateGuidanceResult {
  const item = findDocumentTemplateItem(selection.selection.documentTemplateId);
  if (!item) {
    return { status: "invalid", message: "Unknown document template" };
  }
  const { source } = item;
  const sourceBaseUrl = `https://raw.githubusercontent.com/${source.repo}/${source.ref}`;
  const sourceUrl = (path: string) => {
    return `${sourceBaseUrl}/${path.split("/").map(encodeURIComponent).join("/")}`;
  };
  return {
    status: "resolved",
    render: () => {
      return [
        ...templateFraming("a document"),
        `Selected document template: ${item.title}`,
        `- Public upstream original (fixed commit/path): ${sourceUrl(source.path)}`,
        ...(source.supportingPaths?.length
          ? [
              `- Supporting upstream files (same fixed commit): ${source.supportingPaths.map(sourceUrl).join(", ")}`,
            ]
          : []),
        `- Layout previews: ${item.previewPages.join(", ")}`,
        "- Read the complete upstream template, including its supporting files and referenced content, styles, fonts, and assets at their pinned versions. Preserve its content organization and visual design together: typography, color, columns, tables, charts, and callouts. Use the previews to check fidelity to the original.",
        "- Replace sample content, branding, and payment links with the user's facts; leave missing details as placeholders. Recalculate totals and keep dates, units, identifiers, and repeated values consistent.",
      ].join("\n");
    },
  };
}
