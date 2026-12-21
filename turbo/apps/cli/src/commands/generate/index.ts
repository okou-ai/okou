import { Command } from "commander";
import { imageCommand } from "./image";
import { createGetGenerationCommand } from "./get";
import { imageBatchCommand } from "./image-batch";
import {
  dashboardDesignCommand,
  docsDesignCommand,
  mobileAppDesignCommand,
  posterCommand,
  reportCommand,
} from "./artifacts";
import { presentationCommand } from "./presentation";
import { createSpriteCommand } from "./sprite";
import { websiteCommand } from "./website";
import { createListerOnlyCommand } from "./lister-only";
import { isPaidToolEnabled } from "../../lib/command/paid-tools";

const musicCommand = createListerOnlyCommand({
  name: "music",
  generationType: "music",
  description: "List connectors that provide music generation",
});

const textCommand = createListerOnlyCommand({
  name: "text",
  generationType: "text",
  description: "List connectors that provide text generation",
});

const codeCommand = createListerOnlyCommand({
  name: "code",
  generationType: "code",
  description: "List connectors that provide code generation",
});

const documentCommand = createListerOnlyCommand({
  name: "document",
  generationType: "document",
  description: "List connectors that provide document generation",
});

function buildGenerateHelpText(): string {
  const imageEnabled = isPaidToolEnabled("image-generation");
  const examples = [
    ...(imageEnabled
      ? [
          '  Generate image:        okou generate image --raw-prompt "A watercolor fox"',
          "  Batch artifact images: okou generate image-batch start images.tsv .image-batch",
        ]
      : []),
    '  Generate deck:         okou generate presentation --prompt "A product roadmap"',
    '  Generate report:       okou generate report --prompt "A Q2 usage report"',
    '  Generate docs:         okou generate docs-design --prompt "A setup guide"',
    '  Generate site:         okou generate website --prompt "A launch site"',
    '  Generate sprite:       okou generate sprite --prompt "A slime monster idle loop"',
    "  Show music choices:    okou generate music",
    "",
    "  Show image choices:    okou generate image",
    "  Show report choices:   okou generate report",
    "  Use a connector:       okou generate music --provider <connector>",
    ...(imageEnabled
      ? [
          "  Force built-in:        okou generate image --provider built-in --raw-prompt ...",
        ]
      : []),
  ];

  return `
Examples:
${examples.join("\n")}

Routing:
  - For Word, PDF or spreadsheet authoring without a selected template, follow https://github.com/okou-ai/okou-skills/blob/main/office/SKILL.md. For event flyers use https://github.com/okou-ai/okou-skills/blob/main/event-flyer-pack/SKILL.md.
  - For a reusable presentation template from an uploaded deck run okou resource pull skill:presentation-reverse-template --dir ./generated/resources and follow ./generated/resources/reverse-template/SKILL.md. For ordered page images use okou presentation screenshot --help.
  - If the task includes an attached generation template, follow that template's exact commands and resources. Do not run generic provider discovery unless the template names it as a fallback.
  - When the type is known, run "okou generate <type> --help" directly before execution and reuse help already read for the same CLI version and context. Do not unconditionally chain root, group, and leaf help; flags differ by command.
  - Run this root help only when the type is unknown. Run "okou generate <type>" without generation input only when provider or registry discovery is needed. If the user named a provider, use --provider <name> directly when the type supports it instead of listing every provider.
  - Built-in generation surfaces are ${imageEnabled ? "image, " : ""}presentation, website, and the listed HTML artifact types. Music, text, code, and document use connectors. Do not infer unsupported types.

Execution:
  - Use ${imageEnabled ? "--provider built-in for Okou execution or " : ""}--provider <connector> for connector skill-invocation guidance where offered.
${imageEnabled ? '  - Image generation returns a durable job receipt immediately by default. For natural-language tasks requesting a final image, use "okou generate image ... --wait" explicitly and retrieve and deliver the final artifact before marking the task complete; a queued/running receipt is not a completed image. Use "okou generate get <generation-id>" to query independently, optionally with --out <path> to download a completed image. Add get --refresh to advance that job once before querying, including after a wait timeout. Never submit a duplicate to check progress.\n' : ""}\
  - For other Okou generations, wait for completion and use the returned artifact. Do not recreate the result because generation is taking time.
  - Media and connector-backed generation types may expose --provider for Okou or connector execution guidance.
  - HTML artifact types use registry-backed --design-system and --template selection.`;
}

export function createGenerateCommand(): Command {
  const imageEnabled = isPaidToolEnabled("image-generation");
  const command = new Command()
    .name("generate")
    .description(
      "Generate assets via Okou's built-in pipelines or get connector skill-invocation guidance",
    )
    .addCommand(
      imageEnabled
        ? imageCommand
        : createListerOnlyCommand({
            name: "image",
            generationType: "image",
            description: "List connectors that provide image generation",
          }),
    )
    .addCommand(createGetGenerationCommand());
  if (imageEnabled) command.addCommand(imageBatchCommand);
  return command
    .addCommand(presentationCommand)
    .addCommand(reportCommand)
    .addCommand(docsDesignCommand)
    .addCommand(posterCommand)
    .addCommand(dashboardDesignCommand)
    .addCommand(mobileAppDesignCommand)
    .addCommand(websiteCommand)
    .addCommand(createSpriteCommand())
    .addCommand(musicCommand)
    .addCommand(textCommand)
    .addCommand(codeCommand)
    .addCommand(documentCommand)
    .addHelpText("after", buildGenerateHelpText)
    .addHelpText(
      "afterAll",
      `
Before generating:
  - Honor the requested format, references, template and provider. Use the
    built-in default when available and suitable. Follow connector guidance
    for a named provider. Ask for missing essential inputs and clarify material
    choices about style, licensing, format or account use.
  - Confirm significant credit spend unless the request implies it. Respect
    tool restrictions and approval requirements. For insufficient credits run
    okou doctor credit. Deliver the final artifact link, not a job receipt.`,
    );
}
