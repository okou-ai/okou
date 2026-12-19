import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import {
  type ContentBundleFile,
  readContentBundle,
} from "@okouai/core/content-bundle";
import { Command } from "commander";
import { ApiRequestError } from "../../lib/api/core/client-factory";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import {
  getConnectorSkill,
  onDemandConnectorSkillsEnabled,
} from "../../lib/api/domains/connectors";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { downloadArchive } from "../../lib/download-archive";
import { generateMcpSkill } from "../mcp/skill";

async function skillFiles(slug: string): Promise<readonly ContentBundleFile[]> {
  let download;
  try {
    download = await getConnectorSkill(slug);
  } catch (error) {
    if (
      !(error instanceof ApiRequestError) ||
      error.status !== 404 ||
      error.code !== "NOT_FOUND" ||
      !decodeSandboxTokenPayload()?.capabilities.includes("connector:read")
    ) {
      throw error;
    }
    // The skill endpoint also returns NOT_FOUND when the rollout is disabled.
    if (!(await onDemandConnectorSkillsEnabled())) throw error;
    const skill = await generateMcpSkill(slug);
    if (!skill) throw error;
    return [{ path: "SKILL.md", content: Buffer.from(skill) }];
  }
  const { downloadUrl, ...bundle } = download;
  return readContentBundle(await downloadArchive(downloadUrl), bundle);
}

export const skillCommand = new Command()
  .name("skill")
  .description(
    "Print the path to SKILL.md. In a Run, generate it from MCP tools if no published skill exists.",
  )
  .argument("<slug>", "Exact slug from okou connector search")
  .action(
    withErrorHandler(async (slug: string) => {
      const files = await skillFiles(slug);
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
