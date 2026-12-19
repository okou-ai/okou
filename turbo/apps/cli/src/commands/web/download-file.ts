import { getCatalogReference } from "../../lib/api/domains/run-resources";
import { basename, join } from "path";
import { tmpdir } from "os";
import { Command } from "commander";
import { downloadEditableFile } from "../../lib/api/domains/artifact-edits";
import { downloadWebFile } from "../../lib/api/domains/web";
import { withErrorHandler } from "../../lib/command/with-error-handler";

/**
 * Derive a local output path for a web-uploaded file id.
 * Uses the system temp directory.
 *
 * `basename` strips any path separators from `fileId` so a hostile id like
 * `../etc/passwd` cannot escape `tmpdir()`.
 */
function defaultOutPath(fileId: string): string {
  return join(tmpdir(), `web-${basename(fileId)}`);
}

export function createDownloadFileCommand(name: string, invocation: string) {
  return new Command(name)
    .description(
      "Download a file or complete hosted site by ID or authorized artifact reference",
    )
    .argument(
      "<file-id>",
      "File UUID, artifact URL, or /artifacts/<hash> reference",
    )
    .option(
      "-o, --out <path>",
      "Output file path, or directory for a hosted site (default: /tmp/web-<file-id>)",
    )
    .option("--catalog-id", "Interpret the argument as a catalog artifact UUID")
    .option(
      "--for-edit",
      "Download the current editable file and print its catalog ID and base revision",
    )
    .addHelpText(
      "after",
      `
Examples:
  Download by catalog ID:        ${invocation} <artifact-id> --catalog-id -o ./report.pdf
  Download to default temp path: ${invocation} /artifacts/abc123def4.pdf
  Download to explicit path:     ${invocation} /artifacts/abc123def4.pdf -o /tmp/report.pdf
  Start an in-place edit:        ${invocation} /artifacts/abc123def4.png --for-edit -o ./original.png
  Download from an artifact URL: ${invocation} https://app.okou.ai/artifacts/abc123def4.pdf
  Download a complete site:     ${invocation} /artifacts/abc123def4.html -o /tmp/site

Output:
  Prints a JSON object to stdout on success:
    {"path":"/tmp/web-abc123def4.pdf","mimetype":"application/pdf","size":12345}
  --for-edit accepts an artifact link or catalog ID. The result includes the original filename, url, artifactId, and revision of the downloaded bytes. Use that revision with okou web upload-file --replace <artifactId> --base-revision <revision> -f <edited-file>.
  Hosted sites return a directory, the entrypoint, file count, and total size:
    {"path":"/tmp/site","mimetype":"text/html","size":12345,"fileCount":3,"entrypoint":"/tmp/site/index.html"}

How to read the downloaded file:
  - Images (png/jpg/gif/webp/svg): open the file path with your image viewing tool
  - Videos (mp4/mov/webm): extract frames with
      ffmpeg -i <path> -vf "fps=1" -q:v 2 /tmp/<file-id>_frame_%03d.jpg
  - PDF/text/csv/json/markdown: read the file directly

Notes:
  - Use this command for the ID in a [Web file] block, an artifact URL, or a /artifacts/<hash> reference
  - Artifact references require artifact:read and allow owned, organization-shared, or public artifacts under their current access policy
  - Raw file IDs and /api/web/file-url URLs require file:read and retain their existing file access checks
  - Hosted sites download every HTML page and asset in the authorized publication, preserving directories and verifying size/hash
  - For sites, --out is a directory that must be empty or not exist; external URLs are not mirrored
  - Shared sites use their current visibility and shared publication
  - The output path is local to this runtime; users cannot open it directly
  - Authenticates access via OKOU_TOKEN; delivery URLs do not receive the token
  - Streams the file bytes directly to disk`,
    )
    .action(
      withErrorHandler(
        async (
          fileId: string,
          options: { out?: string; forEdit?: boolean; catalogId?: boolean },
        ) => {
          const outPath = options.out ?? defaultOutPath(fileId);
          const result = options.forEdit
            ? await downloadEditableFile(fileId, outPath)
            : await downloadWebFile(
                options.catalogId ? await getCatalogReference(fileId) : fileId,
                outPath,
              );
          console.log(JSON.stringify(result));
        },
      ),
    );
}

export const downloadFileCommand = createDownloadFileCommand(
  "download-file",
  "okou web download-file",
);
