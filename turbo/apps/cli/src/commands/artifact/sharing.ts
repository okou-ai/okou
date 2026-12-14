import { Command, Option } from "commander";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  artifactAccessContract,
  artifactEmailInvitationSchema,
  artifactShareEmailSchema,
  artifactShareRoleSchema,
  type ArtifactShareRole,
} from "@okouai/api-contracts/contracts/artifact-access";
import type { ArtifactShareTarget } from "@okouai/api-contracts/contracts/artifact-shares";
import {
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import { resolveArtifactShareTarget } from "../../lib/api/domains/artifact-shares";
import { withErrorHandler } from "../../lib/command/with-error-handler";

interface SharingOptions {
  readonly kind?: ArtifactShareTarget["kind"];
  readonly email?: string;
  readonly role?: ArtifactShareRole;
  readonly user?: string;
  readonly invitation?: string;
  readonly json?: boolean;
}

async function ownedArtifactId(artifact: string, kind: SharingOptions["kind"]) {
  const target = await resolveArtifactShareTarget(artifact, kind);
  const client = initClient(artifactAccessContract, await getClientConfig());
  const visibility = await client.getVisibility({
    params: { artifactId: target.artifactId ?? target.id },
  });
  if (visibility.status !== 200) {
    handleError(visibility, "Could not read artifact sharing");
  }
  return { client, artifactId: visibility.body.artifactId };
}

function sharingCommand(name: string, description: string) {
  return new Command(name)
    .description(description)
    .argument("<artifact>", "Owned artifact URL or /artifacts/<reference> path")
    .addOption(
      new Option("--kind <kind>", "Use a raw file or deployment UUID").choices([
        "file",
        "html",
      ]),
    )
    .option("--json", "Output the confirmed result as JSON")
    .addHelpText(
      "after",
      `
Notes:
  - Only the owner in the original workspace can manage recipients
  - These commands do not change the general audience; switch a public artifact to only-me before managing individual access
  - External recipients sign in or register with the verified invited email; they do not join the workspace
  - Processing an invitation does not confirm email delivery`,
    );
}

export function createArtifactSharingCommands(): Command[] {
  const invite = sharingCommand(
    "invite",
    "Invite an email to view or edit an artifact without joining the workspace",
  )
    .requiredOption("--email <email>", "Full recipient email address")
    .addOption(
      new Option("--role <role>", "Recipient access")
        .choices(["viewer", "editor"])
        .default("viewer"),
    )
    .action(
      withErrorHandler(
        async (
          artifact: string,
          _options: SharingOptions,
          command: Command,
        ) => {
          const options = command.optsWithGlobals<SharingOptions>();
          const email = artifactShareEmailSchema.parse(options.email);
          const { client, artifactId } = await ownedArtifactId(
            artifact,
            options.kind,
          );
          const response = await client.addShare({
            params: { artifactId },
            body: { email, role: options.role },
          });
          if (response.status !== 200 && response.status !== 202) {
            handleError(
              response,
              "Could not process the sharing invitation. Read artifact shares before retrying.",
            );
          }
          if (options.json) {
            console.log(JSON.stringify(response.body));
          } else {
            console.log(
              `Invitation processed for ${email}${response.status === 202 ? "; pending verified-email sign-in" : ""}.`,
            );
            console.log(
              "Use okou artifact shares to inspect or revoke access. Email delivery is not confirmed.",
            );
          }
        },
      ),
    );
  const list = sharingCommand(
    "shares",
    "List recipient access and pending email invitations",
  ).action(
    withErrorHandler(
      async (artifact: string, _options: SharingOptions, command: Command) => {
        const options = command.optsWithGlobals<SharingOptions>();
        const { client, artifactId } = await ownedArtifactId(
          artifact,
          options.kind,
        );
        const response = await client.listShares({ params: { artifactId } });
        if (response.status !== 200) {
          handleError(response, "Could not list artifact sharing");
        }
        if (options.json) {
          console.log(JSON.stringify(response.body));
          return;
        }
        // New CLI -> old API during deployment/rollback. Remove with #55732
        // once no serving or retained rollback API omits invitations or share roles.
        const { shares, invitations = [] } = response.body;
        if (shares.length + invitations.length === 0) {
          console.log(
            "No individual recipients. Use okou artifact invite <artifact> --email person@example.com.",
          );
        }
        for (const share of shares) {
          console.log(
            `${share.email}  ${share.role ?? "role unavailable"}  --user ${share.userId}`,
          );
        }
        for (const pending of invitations) {
          console.log(
            `${pending.email}  ${pending.role}  pending  --invitation ${pending.invitationId}`,
          );
        }
      },
    ),
  );
  const management = ["revoke", "role"].map((operation) => {
    const cmd = sharingCommand(
      operation,
      operation === "role"
        ? "Change a recipient or pending invitation's role"
        : "Revoke a recipient grant or pending email invitation",
    )
      .addOption(
        new Option(
          "--user <user-id>",
          "Recipient ID from artifact shares",
        ).conflicts("invitation"),
      )
      .option(
        "--invitation <id>",
        "Pending invitation ID from artifact shares",
      );
    if (operation === "role") {
      cmd.addOption(
        new Option("--role <role>", "Recipient access")
          .choices(["viewer", "editor"])
          .makeOptionMandatory(),
      );
    }
    return cmd.action(
      withErrorHandler(
        async (
          artifact: string,
          _options: SharingOptions,
          command: Command,
        ) => {
          const options = command.optsWithGlobals<SharingOptions>();
          if (!options.user && !options.invitation) {
            throw new Error(
              "Use --user or --invitation with an ID from okou artifact shares.",
            );
          }
          const { client, artifactId } = await ownedArtifactId(
            artifact,
            options.kind,
          );
          const recipient:
            | { artifactId: string; userId: string }
            | { artifactId: string; invitationId: string } = options.user
            ? { artifactId, userId: options.user }
            : {
                artifactId,
                invitationId:
                  artifactEmailInvitationSchema.shape.invitationId.parse(
                    options.invitation,
                  ),
              };
          const response =
            operation === "role"
              ? "userId" in recipient
                ? await client.updateShareRole({
                    params: recipient,
                    body: { role: artifactShareRoleSchema.parse(options.role) },
                  })
                : await client.updateInvitationRole({
                    params: recipient,
                    body: { role: artifactShareRoleSchema.parse(options.role) },
                  })
              : "userId" in recipient
                ? await client.removeShare({
                    params: recipient,
                  })
                : await client.removeInvitation({
                    params: recipient,
                  });
          if (response.status !== 200) {
            handleError(
              response,
              "Sharing changed or is unavailable. Run okou artifact shares before retrying.",
            );
          }
          console.log(
            options.json
              ? JSON.stringify(response.body)
              : operation === "role"
                ? `Recipient role changed to ${options.role}.`
                : "Recipient access revoked.",
          );
        },
      ),
    );
  });
  return [invite, list, ...management];
}
