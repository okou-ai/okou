import { Command } from "commander";
import { PRESENTATION_DESIGN_INSTRUCTION } from "@okouai/core/presentation-generation-instructions";
import { readTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";
import { getTemplateDownload } from "../lib/api/domains/run-resources";
import { withErrorHandler } from "../lib/command/with-error-handler";
import { downloadArchive } from "../lib/download-archive";
import { writeSkillDirectory } from "../lib/write-skill-directory";

export const templateCommand = new Command("template")
  .description("Download the selected custom template")
  .addCommand(
    new Command("pull")
      .description(
        "Fetch an authorized template package and print the path to SKILL.md",
      )
      .argument("<template-id>", "Template UUID from the user message")
      .option(
        "--presentation",
        "Use the imported presentation collection when specified by the message",
      )
      .action(
        withErrorHandler(
          async (id: string, options: { presentation?: boolean }) => {
            const { downloadUrl, templateKind, ...descriptor } =
              await getTemplateDownload(
                id,
                options.presentation ? "presentation" : "custom",
              );
            const files = readTemplateGuidanceBundle(
              await downloadArchive(downloadUrl),
              descriptor,
            );
            const instructions = files.map((file) => {
              if (templateKind !== "presentation" || file.path !== "SKILL.md") {
                return file;
              }
              return {
                ...file,
                content: Buffer.concat([
                  file.content,
                  Buffer.from(`\n\n${PRESENTATION_DESIGN_INSTRUCTION}\n`),
                ]),
              };
            });
            console.log(await writeSkillDirectory(instructions, "template"));
          },
        ),
      ),
  );
