import { cp, mkdtemp, readFile, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";

import * as tar from "tar";

import {
  isPresentationCmfRelease,
  isPresentationLiteRelease,
  isWebsiteRelease,
  listFiles,
  readJson,
  sha256,
} from "./shared.mjs";

export function registryArchiveDescriptor(archive) {
  const digest = sha256(archive);
  return {
    format: "registry-tar-gzip-v1",
    sha256: digest,
    archiveBytes: archive.byteLength,
    objectKey: `registry-archives/v1/${digest}.tar.gz`,
  };
}

export async function createArchive(
  sourceDir,
  slug,
  archivePath,
  templateDir = path.join(sourceDir, slug),
) {
  if (path.resolve(templateDir) === path.resolve(sourceDir, slug)) {
    await tar.create(
      {
        cwd: sourceDir,
        file: archivePath,
        gzip: true,
        noMtime: true,
        portable: true,
      },
      [slug],
    );
    return;
  }
  const stageRoot = await mkdtemp(
    path.join(tmpdir(), `presentation-${slug}-stage-`),
  );
  try {
    await cp(templateDir, path.join(stageRoot, slug), { recursive: true });
    await tar.create(
      {
        cwd: stageRoot,
        file: archivePath,
        gzip: true,
        noMtime: true,
        portable: true,
      },
      [slug],
    );
  } finally {
    await rm(stageRoot, { recursive: true, force: true });
  }
}

export async function withExtractedArchive(archivePath, prefix, operation) {
  const root = await mkdtemp(path.join(tmpdir(), prefix));
  try {
    await tar.extract({ file: archivePath, cwd: root, gzip: true });
    return await operation(root);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
}

function nativePaletteManifest(release) {
  return release.resourceId === "template:pptx-bloom-runbook"
    ? { relativePath: "assets/bloom/palettes.json", wrapped: true }
    : { relativePath: "assets/palettes.json", wrapped: false };
}

function requiredTemplateFiles(release) {
  if (isWebsiteRelease(release)) {
    return ["SKILL.md", "template.json", "design-system.md"];
  }
  if (isPresentationLiteRelease(release)) {
    return ["SKILL.md", "template.html", "build.py", "chalk.py", "qa.mjs"];
  }
  if (isPresentationCmfRelease(release)) {
    return [
      "SKILL.md",
      "design-system.md",
      "authoring-core.md",
      "manifest.json",
      "layouts/theme.css",
      "layouts/player.js",
      "tools/build.py",
      `color-systems/${release.defaultColorSystem}.css`,
    ];
  }
  if (release.resourceId.startsWith("template:pptx-")) {
    return [
      "SKILL.md",
      "deck.types.ts",
      nativePaletteManifest(release).relativePath,
      "scripts/generate.mjs",
      "scripts/package.json",
      "scripts/package-lock.json",
    ];
  }
  return [
    "SKILL.md",
    "design-system.md",
    "layouts/shared-shell.html",
    `color-systems/${release.defaultColorSystem}.css`,
  ];
}

async function assertRequiredFiles(templateDir, release, label) {
  for (const relativePath of requiredTemplateFiles(release)) {
    const fileStat = await stat(path.join(templateDir, relativePath));
    if (!fileStat.isFile() || fileStat.size === 0) {
      throw new Error(
        `${release.slug} ${label}: ${relativePath} is missing or empty`,
      );
    }
  }
}

function colorReferences(contents) {
  return contents.matchAll(
    /(?<![\w/.-])((?:\.\.\/)*color-systems\/[\w.-]+\.css)/g,
  );
}

async function danglingColorReferences(templateDir, relativePaths) {
  const present = new Set(relativePaths);
  const dangling = [];

  for (const relativePath of relativePaths) {
    if (!/\.(md|html|css|js|sh)$/.test(relativePath)) {
      continue;
    }
    const contents = await readFile(
      path.join(templateDir, relativePath),
      "utf8",
    );
    for (const match of colorReferences(contents)) {
      const target = path.posix.normalize(
        path.posix.join(path.posix.dirname(relativePath), match[1]),
      );
      if (target.startsWith("..") || !present.has(target)) {
        dangling.push(`${relativePath} -> ${match[1]}`);
      }
    }
  }
  return dangling;
}

export async function inspectTemplateDirectory(templateDir, release, label) {
  await assertRequiredFiles(templateDir, release, label);
  const skill = await readFile(path.join(templateDir, "SKILL.md"), "utf8");
  if (skill.length < 1024) {
    throw new Error(
      `${release.slug} ${label}: SKILL.md is too short to be guidance`,
    );
  }

  if (isWebsiteRelease(release)) {
    const metadata = await readJson(path.join(templateDir, "template.json"));
    if (
      metadata === null ||
      typeof metadata !== "object" ||
      Array.isArray(metadata)
    ) {
      throw new Error(
        `${release.slug} ${label}: template.json must be a JSON object`,
      );
    }
    return { skillBytes: skill.length, colorSystemCount: 0 };
  }

  if (isPresentationLiteRelease(release)) {
    return { skillBytes: skill.length, colorSystemCount: 0 };
  }

  if (isPresentationCmfRelease(release)) {
    const manifest = await readJson(path.join(templateDir, "manifest.json"));
    if (
      manifest === null ||
      typeof manifest !== "object" ||
      Array.isArray(manifest)
    ) {
      throw new Error(
        `${release.slug} ${label}: manifest.json must be a JSON object`,
      );
    }
    const relativePaths = await listFiles(templateDir);
    const colorSystemCount = relativePaths.filter((relativePath) => {
      return (
        relativePath.startsWith("color-systems/") &&
        relativePath.endsWith(".css")
      );
    }).length;
    return { skillBytes: skill.length, colorSystemCount };
  }

  if (release.resourceId.startsWith("template:pptx-")) {
    const manifest = nativePaletteManifest(release);
    const data = await readJson(path.join(templateDir, manifest.relativePath));
    const palettes = manifest.wrapped ? data.palettes : data;
    if (!Object.hasOwn(palettes, release.defaultColorSystem)) {
      throw new Error(
        `${release.slug} ${label}: default palette ${release.defaultColorSystem} is missing`,
      );
    }
    return {
      skillBytes: skill.length,
      colorSystemCount: Object.keys(palettes).length,
    };
  }

  const relativePaths = await listFiles(templateDir);
  const dangling = await danglingColorReferences(templateDir, relativePaths);
  if (dangling.length > 0) {
    throw new Error(
      `${release.slug} ${label}: colour-system references do not resolve inside the package (${dangling.join(", ")})`,
    );
  }

  const colorSystemCount = relativePaths.filter((relativePath) => {
    return relativePath.startsWith("color-systems/");
  }).length;
  return { skillBytes: skill.length, colorSystemCount };
}

export async function inspectArchive(archivePath, release, label) {
  return await withExtractedArchive(
    archivePath,
    `presentation-${release.slug}-${label}-`,
    async (root) => {
      return await inspectTemplateDirectory(
        path.join(root, release.slug),
        release,
        label,
      );
    },
  );
}
