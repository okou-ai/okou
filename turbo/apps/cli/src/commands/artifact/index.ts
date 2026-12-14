import { Command, Option } from "commander";
import type { ArtifactShareTarget } from "@okouai/api-contracts/contracts/artifact-shares";
import {
  getArtifactShareStatus,
  resolveArtifactShareTarget,
  setArtifactAudience,
  type ArtifactShareStatus,
} from "../../lib/api/domains/artifact-shares";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { createDownloadFileCommand } from "../web/download-file";
import { createArtifactSharingCommands } from "./sharing";
import {
  createArtifactFavoriteCommand,
  createArtifactFavoritesCommand,
  createArtifactUnfavoriteCommand,
} from "./favorites";

const audiences = {
  "only-me": "private",
  org: "organization",
  public: "public",
} as const;
type Visibility = keyof typeof audiences;

const visibilities: Record<ArtifactShareStatus["audience"], Visibility> = {
  private: "only-me",
  organization: "org",
  public: "public",
};

interface ArtifactOptions {
  readonly visibility?: Visibility;
  readonly kind?: ArtifactShareTarget["kind"];
  readonly json?: boolean;
}

function printStatus(status: ArtifactShareStatus, json: boolean | undefined) {
  const result = {
    visibility: visibilities[status.audience],
    url: status.ownerUrl,
    organization: status.organization,
    selectedTarget: status.selectedTarget,
  };
  if (json) {
    console.log(JSON.stringify(result));
    return;
  }
  console.log(`Visibility: ${result.visibility}`);
  console.log(`Organization: ${result.organization.name}`);
  if (status.audience !== "private" && result.selectedTarget) {
    console.log(
      `Shared artifact: ${result.selectedTarget.kind} ${result.selectedTarget.id}`,
    );
  }
  console.log(`URL: ${result.url}`);
}

export const artifactCommand = new Command("artifact")
  .description(
    "Manage artifact sharing, visibility, downloads, and personal favorites",
  )
  .argument("<artifact>", "Owned /artifacts/<reference> path or artifact URL")
  .addOption(
    new Option(
      "--visibility <visibility>",
      "Set who can access the artifact",
    ).choices(["only-me", "org", "public"]),
  )
  .addOption(
    new Option(
      "--kind <kind>",
      "Use a file or hosted deployment UUID instead of a reference",
    ).choices(["file", "html"]),
  )
  .option("--json", "Output visibility, URL, and artifact identity as JSON")
  .addCommand(createDownloadFileCommand("download", "okou artifact download"))
  .addCommand(createArtifactFavoriteCommand())
  .addCommand(createArtifactUnfavoriteCommand())
  .addCommand(createArtifactFavoritesCommand())
  .addHelpText(
    "after",
    `
Examples:
  Read visibility:    okou artifact /artifacts/abc123def4.pdf --json
  Invite by email:    okou artifact invite /artifacts/abc123def4.mp4 --email person@example.com
  List recipients:    okou artifact shares /artifacts/abc123def4.mp4 --json
  Change access:      okou artifact role /artifacts/abc123def4.mp4 --user <user-id> --role editor
  Revoke invitation:  okou artifact revoke /artifacts/abc123def4.mp4 --invitation <invitation-id>
  Favorite:           okou artifact favorite /artifacts/abc123def4.pdf
  List favorites:     okou artifact favorites --json
  Remove favorite:    okou artifact unfavorite <catalog-artifact-id>
  Only me:            okou artifact /artifacts/abc123def4.pdf --visibility only-me
  Organization:       okou artifact /artifacts/abc123def4.pdf --visibility org
  Public:             okou artifact /artifacts/abc123def4.html --visibility public
  Download a file:    okou artifact download /artifacts/abc123def4.pdf -o /tmp/report.pdf
  Edit a file:        okou artifact download /artifacts/abc123def4.png --for-edit -o ./original.png
                      okou web upload-file -f ./original.png --replace /artifacts/abc123def4.png --base-revision <revision>
  Download a site:    okou artifact download /artifacts/abc123def4.html -o /tmp/site
  Use a file ID:      okou artifact <file-id> --kind file --visibility org
  Use a deployment:   okou artifact <deployment-id> --kind html --visibility public

Notes:
  - Without --visibility, read the current visibility and URL without changing permissions
  - only-me revokes sharing; org requires current membership in the artifact's original organization
  - public allows anyone with the returned stable App artifact URL to access the shared artifact
  - Every visibility returns the stable App artifact URL; delivery aliases are not printed
  - Uses OKOU_TOKEN; reading visibility requires artifact:read and setting it also requires artifact:write
  - Downloads use artifact:read for owned, organization-shared, or public references under their current access policy; raw file IDs use file:read
  - Hosted sites download all pages and assets into --out as a directory, preserving the authorized publication
  - Download parameters match okou web download-file; see okou artifact download -h
  - Email invitations grant access only to the recipient; they do not add workspace members
  - Unregistered recipients claim invitations by signing in with the verified invited email
  - A processed invitation does not confirm email delivery
  - Visibility capabilities are issued to new runs
  - Only the owner in the original organization can manage an artifact's visibility
  - Change visibility only when the user requests it; uploads, generation, and hosting retain their existing privacy
  - There is one active audience. Switching to org or only-me revokes the old public link
  - Previously issued temporary previews retain their expiration; downloaded content cannot be recalled
  - Repeating the same visibility for the same artifact reuses the existing audience grant
  - Every new hosted publication requires its own explicit --visibility org or public to be shared
  - Return the exact URL printed by the command, never a temporary preview URL
  - If an update fails, rerun without --visibility before retrying; the permission change may have applied`,
  )
  .action(
    withErrorHandler(async (artifact: string, options: ArtifactOptions) => {
      const target = await resolveArtifactShareTarget(artifact, options.kind);
      const status = options.visibility
        ? await setArtifactAudience(target, audiences[options.visibility])
        : await getArtifactShareStatus(target);
      printStatus(status, options.json);
    }),
  );

for (const command of createArtifactSharingCommands()) {
  artifactCommand.addCommand(command);
}
