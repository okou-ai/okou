import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import type { ContentBundleFile } from "@okouai/core/content-bundle";
export async function writeSkillDirectory(
  files: readonly ContentBundleFile[],
  source: "connector" | "template",
) {
  if (
    !files.some((file) => {
      return file.path === "SKILL.md";
    })
  ) {
    throw new Error(
      source === "connector"
        ? "Connector skill archive is missing SKILL.md"
        : "Template archive is missing SKILL.md",
    );
  }
  const directory = await mkdtemp(join(tmpdir(), `okou-${source}-`));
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
  return join(directory, "SKILL.md");
}
