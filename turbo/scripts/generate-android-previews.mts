import { readFileSync, writeFileSync } from "node:fs";
import { parseArgs } from "node:util";
import {
  officialPreviewUrls,
  officialTemplatePreviewContentType,
} from "../packages/core/src/official-template-preview";
import { welcomePreviews } from "../packages/core/src/welcome-thread-assets";

const { values } = parseArgs({
  options: { check: { type: "boolean" }, help: { type: "boolean" } },
});
if (values.help) {
  console.log(
    "pnpm --dir turbo generate:android-previews [--check]\nRegenerate OfficialArtifactPreviews.kt or fail on drift without writing (--check).",
  );
  process.exit(0);
}
const target = new URL(
  "../../android/feature/artifacts/src/main/kotlin/ai/okou/android/artifacts/OfficialArtifactPreviews.kt",
  import.meta.url,
);

function literal(value: string): string {
  return JSON.stringify(value).replaceAll("$", "\\$");
}

function entry(key: string, value: string): string {
  const pair = `            ${literal(key)} to ${literal(value)},`;
  // Match the Kotlin formatter's wrapping of long map entries.
  return pair.length <= 100
    ? pair
    : `            ${literal(key)} to\n                ${literal(value)},`;
}

const media: string[] = [];
const websites: string[] = [];
const types: string[] = [];
for (const url of new Set(officialPreviewUrls)) {
  const type = officialTemplatePreviewContentType(url);
  if (type) {
    types.push(entry(url, type));
  }
  const { pathname } = new URL(url);
  const isSite = type
    ? type === "text/html"
    : pathname === "/" || /\.html?$/i.test(pathname);
  const urls = isSite ? websites : media;
  urls.push(`            ${literal(url)},`);
}

const output = `package ai.okou.android.artifacts

// Generated from Core by pnpm --dir turbo generate:android-previews.
// Match complete URLs only. A static host can also serve unrelated HTML.
object OfficialArtifactPreviews {
    val mediaUrls: Set<String> =
        setOf(
${media.join("\n")}
        )

    val explicitContentTypes: Map<String, String> =
        mapOf(
${types.join("\n")}
        )

    val websiteUrls: Set<String> =
        setOf(
${websites.join("\n")}
        )

    val welcomeSiteCoverUrls: Map<String, String> =
        mapOf(
${welcomePreviews.map(({ url, image }) => entry(url, image)).join("\n")}
        )
}
`;

if (!values.check) {
  writeFileSync(target, output);
} else if (readFileSync(target, "utf8") !== output) {
  console.error(
    "OfficialArtifactPreviews.kt is stale. Run pnpm --dir turbo generate:android-previews and commit the result.",
  );
  process.exitCode = 1;
}
