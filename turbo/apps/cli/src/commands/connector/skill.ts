import { writeSkillDirectory } from "../../lib/write-skill-directory";
import {
  type ContentBundleFile,
  readContentBundle,
} from "@okouai/core/content-bundle";
import { Command } from "commander";
import { ApiRequestError } from "../../lib/api/core/client-factory";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { getConnectorSkill } from "../../lib/api/domains/connectors";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { downloadArchive } from "../../lib/download-archive";
import { generateMcpSkill } from "../mcp/skill";
import { workspaceMcpOnly } from "../../lib/okou-env";
import { GMAIL_MCP_REQUIRED } from "./gmail-guidance";

async function skillFiles(slug: string): Promise<readonly ContentBundleFile[]> {
  if (slug === "gmail" && workspaceMcpOnly()) {
    throw new Error(GMAIL_MCP_REQUIRED);
  }
  let download;
  try {
    download = await getConnectorSkill(slug);
  } catch (error) {
    if (
      !(error instanceof ApiRequestError) ||
      error.status !== 404 ||
      error.code !== "NOT_FOUND" ||
      !decodeSandboxTokenPayload()
    ) {
      throw error;
    }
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
      console.log(await writeSkillDirectory(files, "connector"));
    }),
  );
