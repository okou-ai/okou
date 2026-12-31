import { Command, InvalidArgumentError, Option } from "commander";
import { imageSizeFromFile } from "image-size/fromFile";
import { MAX_SINGLE_PUT_UPLOAD_LABEL } from "@okouai/core/upload-limits";
import { replaceArtifactFile } from "../../lib/api/domains/artifact-edits";
import { uploadWebFile } from "../../lib/api/domains/web";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  createArtifactPresentation,
  parseArtifactTitle,
} from "../shared/artifact-return";
import {
  applyArtifactVisibility,
  createArtifactVisibilityOption,
  type ArtifactVisibility,
} from "../shared/artifact-visibility";

interface UploadFileOptions {
  readonly file: string;
  readonly title?: string;
  readonly replace?: string;
  readonly baseRevision?: string;
  readonly contentType?: string;
  readonly json?: boolean;
  readonly visibility?: ArtifactVisibility;
}

async function previewSize(path: string, contentType: string) {
  if (!contentType.startsWith("image/")) {
    return;
  }
  try {
    const { width, height, orientation } = await imageSizeFromFile(path);
    return orientation && orientation >= 5 && orientation <= 8
      ? `${height}x${width}`
      : `${width}x${height}`;
  } catch {
    // The upload already succeeded. Unsupported image headers still have a usable link.
    return;
  }
}

async function uploadNewFile(options: UploadFileOptions) {
  const uploaded = await uploadWebFile(options.file, {
    contentType: options.contentType,
    title: options.title,
    purpose: "artifact",
    requirePrivateArtifact: options.visibility ? true : undefined,
  });
  return applyArtifactVisibility(
    uploaded,
    { kind: "file", id: uploaded.id },
    options.visibility,
  );
}

export const uploadFileCommand = new Command()
  .name("upload-file")
  .description("Upload a local file and print artifact presentation context")
  .requiredOption("-f, --file <path>", "Local file path to upload")
  .option(
    "--title <title>",
    "Give generated content a short, descriptive display name (up to 200 characters). Omit for imported files.",
    parseArtifactTitle,
  )
  .option("--content-type <mime>", "Override inferred content type")
  .addOption(
    new Option(
      "--replace <artifact>",
      "Publish to the original file artifact by link or catalog ID",
    ).conflicts(["visibility", "contentType", "title"]),
  )
  .option(
    "--base-revision <revision>",
    "Revision of the source downloaded with --for-edit; required with --replace",
  )
  .option("--json", "Output metadata and Markdown return forms as JSON")
  .addOption(createArtifactVisibilityOption())
  .addHelpText(
    "after",
    `
Examples:
  Upload a file:           okou web upload-file -f /tmp/report.pdf
  Update an original:      okou web upload-file -f ./edited.png --replace /artifacts/abc123def4.png --base-revision <revision> --json
  Override content-type:   okou web upload-file -f /tmp/data --content-type text/csv
  Machine-readable output: okou web upload-file -f /tmp/report.pdf --json
  Share to organization:   okou web upload-file -f /tmp/report.pdf --visibility org

Output:
  By default, prints artifact presentation context with inline-link and rich-preview Markdown forms.
  With --json, prints metadata plus inlineMarkdownLink, previewMarkdownBlock, and artifactPresentationContext.

Notes:
  - For an in-place edit, download with okou artifact download <artifact> --for-edit first. --replace requires current edit access and the downloaded revision, preserves the original link and sharing, and fails on a concurrent change.
  - This delivers a file; it does not publish a static site or user-openable HTML artifact view. Use okou host for that
  - Upload when the user needs the file itself or no hosted, email, cloud-document, or other destination already provides access
  - Avoid duplicate delivery unless the channels serve distinct needs (for example, a live view plus its source file)
  - Authenticates via OKOU_TOKEN
  - Persist the returned stable URL in chat messages
  - Private file URLs require the owner's authentication; they do not grant public access
  - Uploads default to only-me; --visibility org or public explicitly shares the completed file
  - Use okou web download-file <id> to retrieve a private file
  - Max file size: ${MAX_SINGLE_PUT_UPLOAD_LABEL} (single PUT)
  - Markdown, TXT, CSV and TSV files use UTF-8 unless --content-type declares a charset
  - Allowed image types: png / jpeg / gif / webp / avif / svg / bmp / heic / heif / tiff / psd
  - Allowed video types: mp4 / webm / mov
  - Allowed audio types: aac / flac / m4a / mp3 / mp4 / mpga / ogg / opus / wav / webm
  - Allowed document/text types: pdf / txt / csv / tsv / md / html / json / xml / yaml / doc(x/m) / xls(x/m/b) / ppt(x/m) / odt / ods / odp / rtf
  - Allowed archive/data/design types: zip / rar / 7z / tar / gz / tgz / bz2 / xz / pages / numbers / key / parquet / sqlite / epub / ai
  - Use --content-type for ambiguous extensions like .mp4 or .webm when needed`,
  )
  .action(
    withErrorHandler(async (options: UploadFileOptions) => {
      if (
        (options.replace === undefined) !==
        (options.baseRevision === undefined)
      ) {
        throw new InvalidArgumentError(
          "Pass both --replace and --base-revision to update an original file.",
        );
      }
      const result =
        options.replace !== undefined && options.baseRevision !== undefined
          ? await replaceArtifactFile(
              options.replace,
              options.file,
              options.baseRevision,
            )
          : await uploadNewFile(options);
      const presentation = createArtifactPresentation(
        options.title ?? result.filename,
        result.url,
        undefined,
        await previewSize(options.file, result.contentType),
        result.contentType.startsWith("image/"),
      );
      if (options.json) {
        console.log(JSON.stringify({ ...result, ...presentation.json }));
        return;
      }
      console.log(
        [
          options.replace
            ? "Saved to the original artifact."
            : "The artifact upload completed successfully.",
          "",
          presentation.text,
        ].join("\n"),
      );
    }),
  );
