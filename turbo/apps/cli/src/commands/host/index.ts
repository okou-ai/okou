import { Command } from "commander";
import chalk from "chalk";
import {
  hostedArtifactKindSchema,
  hostedSiteTitleSchema,
  type HostedArtifactKind,
} from "@okouai/api-contracts/contracts/host";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { publishStaticSite } from "../../lib/host/publish-static-site";
import { createArtifactPresentation } from "../shared/artifact-return";
import { cloneHostedSiteCommand } from "./clone";
import { deleteHostedSiteCommand } from "./delete";
import { versionsHostedSiteCommand } from "./versions";
import { screenshotHostedSiteCommand } from "./screenshot";
import { completeHostedSiteCommand } from "./complete";
import { titleHostedSiteCommand } from "./title";
import { createHostedSiteBannerCommand } from "./banner";
import {
  hostedSiteVisibilityInstructions,
  type HostedSiteCliVisibility,
} from "../../lib/host/visibility";
import {
  createHostedSiteEmailOption,
  createHostedSiteVisibilityOption,
} from "./visibility-options";
import { createHostedSiteVisibilityCommand } from "./visibility";
import { createHostedSiteDomainCommand } from "./domain";
import { hostedSiteDeliveryInstructions } from "../../lib/host/delivery";

interface HostOptions {
  readonly site?: string;
  readonly baseDeployment?: string;
  readonly title?: string;
  readonly slugSuffix?: string;
  readonly artifactKind?: HostedArtifactKind;
  readonly spa?: boolean;
  readonly json?: boolean;
  readonly preview?: string;
  readonly visibility?: HostedSiteCliVisibility;
  readonly email?: string[];
}

function parseArtifactKind(value: string): HostedArtifactKind {
  return hostedArtifactKindSchema.parse(value);
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

export function createHostCommand(): Command {
  const command = new Command()
    .name("host")
    .description(
      "Publish, redeploy, inspect, clone, and delete static hosted sites",
    )
    .argument("<dir>", "Static build directory, for example ./dist")
    .option(
      "--site <slug>",
      "Preferred site slug; collisions get an automatic suffix",
    )
    .option(
      "--base-deployment <id>",
      "Update the existing site only if this cloned deployment is still current",
    )
    .option("--slug-suffix <suffix>", "Site URL suffix for legacy API servers")
    .option(
      "--title <text>",
      "Initial display title (optional with --base-deployment); redeploys keep the saved title",
    )
    .option(
      "--artifact-kind <kind>",
      "Artifact kind to record for this hosted deployment",
      parseArtifactKind,
    )
    .option("--spa", "Serve unknown HTML navigation paths from index.html")
    .option(
      "--preview <image>",
      "PNG/JPEG artifact cover outside the hosted directory (up to 5 MiB)",
    )
    .option("--json", "Output the result and Markdown return forms as JSON")
    .addOption(createHostedSiteVisibilityOption())
    .addOption(createHostedSiteEmailOption())
    .addCommand(cloneHostedSiteCommand)
    .addCommand(versionsHostedSiteCommand)
    .addCommand(deleteHostedSiteCommand)
    .addCommand(screenshotHostedSiteCommand)
    .addCommand(completeHostedSiteCommand)
    .addCommand(titleHostedSiteCommand)
    .addCommand(createHostedSiteBannerCommand())
    .addCommand(createHostedSiteVisibilityCommand())
    .addCommand(createHostedSiteDomainCommand());
  return command
    .addHelpText("after", () => {
      return `
Examples:
  Capture a cover:      okou host screenshot ./dist --out ./preview.png --spa
  Publish with cover:   okou host ./dist --site my-product-demo --title "Product demo" --spa --preview ./preview.png
  Publish a Vite build:  okou host ./dist --site my-product-demo --title "Product demo" --spa
  Redeploy the same URL: okou host ./dist --site my-product-demo --title "Product demo" --spa
  Change display title: okou host title my-product-demo "New product demo"
  Hide the banner:      okou host banner my-product-demo off
  Invite by email:      okou host ./dist --site my-product-demo --title "Product demo" --visibility email --email person@example.com
  Change audience:      okou host visibility my-product-demo email --email person@example.com
  Connect a domain:     okou host domain --help
  List site versions:    okou host versions my-product-demo
  Clone a hosted site:   okou host clone my-product-demo ./site
  Take a site offline:   okou host delete my-product-demo
  Machine readable:      okou host ./dist --site my-product-demo --title "Product demo" --spa --json

Notes:
  - Publishes a static directory containing index.html. It does not deploy a long-running backend, database, worker, or framework runtime; use the project's deployment workflow for those
  - For an HTML presentation, add --artifact-kind presentation-html
  - --title supplies a human-readable name, independent of the URL slug; it never defaults to --site
  - Existing sites retain their saved title on redeploy; use okou host title to rename them
  - Use a user-selected cover or run host screenshot on the final bundle, inspect the image, and pass --preview; re-capture after editing
  - Preview images upload separately to private artifact storage and feed Artifacts cards; they do not become public files inside your site
  - The returned hosted URL is the user-facing artifact view; a local index.html or localhost server is not
  - Return the exact hosted URL printed by the command
  - ${hostedSiteDeliveryInstructions}
  - Authenticates via OKOU_TOKEN (publish requires host:write; clone requires host:read)
  - ${hostedSiteVisibilityInstructions}
  - Reusing --site redeploys that site when you created it: the hosted URL stays the same and serves the new version
  - okou host delete takes a site and all of its versions offline; redeploying the same --site restores it as a new version
  - To edit a shared original, use okou host clone <site> --json, then publish with --site <publicSlug> --base-deployment <deploymentId> from the clone. Keep the original sharing settings. A stale revision or revoked edit grant stops publication.
  - HTML files may change on every redeploy; every other file must carry a content hash in its name, such as /assets/app-4f3a9c12.js
  - A published non-HTML path keeps its bytes forever. Rename a changed asset with its new content hash instead of republishing the same name
  - Use the returned Site slug with versions or clone to inspect a publication
  - The directory must include index.html
  - Local HTML/CSS asset references must point at files inside the directory`;
    })
    .action(
      withErrorHandler(async (dir: string, options: HostOptions) => {
        if (!options.site) {
          throw new Error("--site is required when publishing a hosted site");
        }
        if (!options.baseDeployment && !options.title?.trim()) {
          throw new Error(
            "--title is required when publishing a hosted site; use a human-readable display name",
          );
        }
        const title =
          options.title === undefined
            ? undefined
            : hostedSiteTitleSchema.parse(options.title);
        const result = await publishStaticSite({
          dir,
          site: options.site,
          baseDeploymentId: options.baseDeployment,
          title,
          slugSuffix: options.slugSuffix,
          artifactKind: options.artifactKind,
          spaFallback: Boolean(options.spa),
          preview: options.preview,
          visibility: options.visibility,
          emails: options.email,
          onProgress: options.json
            ? undefined
            : (progress) => {
                if (progress.phase === "preparing") {
                  console.log(
                    chalk.dim(`Preparing ${progress.fileCount} files...`),
                  );
                  return;
                }
                console.log(chalk.dim(`Uploading ${progress.path}`));
              },
        });

        const presentation = createArtifactPresentation(
          result.title,
          result.aliasUrl ?? result.url,
          hostedSiteDeliveryInstructions,
        );
        if (options.json) {
          const { artifactUrl: _artifactUrl, ...delivery } = result;
          console.log(
            JSON.stringify({
              ...delivery,
              url: result.aliasUrl ?? result.url,
              ...presentation.json,
            }),
          );
          return;
        }

        console.log(chalk.green("✓ Hosted site deployed"));
        console.log(chalk.dim(`  Title: ${result.title}`));
        console.log(chalk.dim(`  Site: ${result.publicSlug}`));
        console.log(chalk.dim(`  Visibility: ${result.visibility}`));
        if (result.shares) {
          console.log(
            chalk.dim(
              `  Sharing invitations processed: ${result.shares.length}`,
            ),
          );
        }
        if (result.deploymentVersion !== undefined) {
          console.log(chalk.dim(`  Version: v${result.deploymentVersion}`));
        }
        if (result.aliasUrl) {
          const target =
            result.isActive === false &&
            result.activeDeploymentVersion !== undefined
              ? `remains on v${result.activeDeploymentVersion}`
              : `v${result.deploymentVersion ?? "?"}`;
          console.log(`  Alias: ${result.aliasUrl} → ${target}`);
        }
        console.log(chalk.dim(`  Deployment: ${result.deploymentId}`));
        console.log(chalk.dim(`  Files: ${result.fileCount.toLocaleString()}`));
        console.log(chalk.dim(`  Size: ${formatBytes(result.size)}`));
        if (!result.aliasUrl) {
          console.log(`  URL: ${result.url}`);
        }
        console.log("");
        console.log(presentation.text);
      }),
    );
}

export const hostCommand = createHostCommand();
