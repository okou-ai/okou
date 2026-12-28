import { Command } from "commander";
import chalk from "chalk";

import { deleteHostedSite } from "../../lib/api/domains/host";
import { siteLabelForApi } from "../../lib/host/hosted-site-label";
import { withErrorHandler } from "../../lib/command/with-error-handler";

interface DeleteOptions {
  readonly json?: boolean;
}

function jsonOption(options: DeleteOptions, command: Command): boolean {
  const parentOptions = command.parent?.opts<DeleteOptions>();
  return Boolean(options.json || parentOptions?.json);
}

// Only `dpl-<uuid>` names a version; other `dpl-` names are ordinary sites.
const VERSION_SLUG_PATTERN =
  /^dpl-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;

/** Accept the printed site slug or its hosted URL; the first label names the site. */
async function siteSlugFromInput(value: string): Promise<string> {
  const trimmed = value.trim();
  const host = trimmed.includes("://") ? new URL(trimmed).hostname : trimmed;
  return siteLabelForApi(host.toLowerCase());
}

export const deleteHostedSiteCommand = new Command()
  .name("delete")
  .description("Take an owned hosted site and all of its versions offline")
  .argument("<site>", "Site slug printed by okou host, or the site URL")
  .option("--json", "Output only the result as JSON")
  .addHelpText(
    "after",
    `
Examples:
  Delete a site:     okou host delete my-product-demo
  Delete by URL:     okou host delete https://my-product-demo.okou.app
  Machine readable:  okou host delete my-product-demo --json

Notes:
  - Authenticates via OKOU_TOKEN
  - Only the site's owner can delete it, from any chat in the organization that published it
  - The site URL and every version URL stop serving immediately
  - Files are kept: current-domain sites can be redeployed with okou host <dir> --site <slug> --title "<display title>" from the chat that published the site
  - Legacy-domain sites can be deleted, but cannot be restored at their old address
  - Deleted versions stay offline after a redeploy`,
  )
  .action(
    withErrorHandler(
      async (site: string, options: DeleteOptions, command: Command) => {
        const slug = await siteSlugFromInput(site);
        if (VERSION_SLUG_PATTERN.test(slug)) {
          throw new Error(
            "Use the site slug or site URL, not a version URL; deleting a site takes every version offline",
          );
        }
        const result = await deleteHostedSite(slug);
        if (jsonOption(options, command)) {
          console.log(JSON.stringify(result));
          return;
        }

        console.log(chalk.green(`✓ Hosted site deleted: ${result.publicSlug}`));
        for (const url of result.offlineUrls) {
          console.log(`  Offline: ${url}`);
        }
        console.log(
          chalk.dim(
            `For current-domain sites, restore from the chat that published it: okou host <dir> --site ${result.site} --title "<display title>"`,
          ),
        );
      },
    ),
  );
