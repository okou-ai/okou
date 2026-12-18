import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { readContentBundle } from "@okouai/core/content-bundle";
import { Command } from "commander";
import { getRunConnectorSkill } from "../../lib/api/domains/connectors";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { downloadArchive } from "../../lib/download-archive";

export const skillCommand = new Command()
  .name("skill")
  .description(
    "Download this Run's connector skill and print the SKILL.md path to read before use",
  )
  .argument("<slug>", "Exact slug from okou connector search")
  .action(
    withErrorHandler(async (slug: string) => {
      const { downloadUrl, ...bundle } = await getRunConnectorSkill(slug);
      const files = readContentBundle(
        await downloadArchive(downloadUrl),
        bundle,
      );
      if (
        !files.some((file) => {
          return file.path === "SKILL.md";
        })
      ) {
        throw new Error("Connector skill archive is missing SKILL.md");
      }
      const directory = await mkdtemp(join(tmpdir(), "okou-connector-"));
      try {
        for (const file of files) {
          const path = join(directory, file.path);
          await mkdir(dirname(path), { recursive: true });
          await writeFile(path, file.content, {
            flag: "wx",
            mode: file.mode ?? 0o600,
          });
        }
      } catch (error) {
        await rm(directory, { recursive: true, force: true });
        throw error;
      }
      console.log(join(directory, "SKILL.md"));
    }),
  );
