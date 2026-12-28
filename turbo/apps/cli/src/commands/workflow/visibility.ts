import { Command, Option } from "commander";
import {
  setWorkflowVisibility,
  setWorkflowAccess,
} from "../../lib/api/domains/workflows";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { resolveWorkflowRef } from "./resolve-workflow-ref";

function visibilityCommand(visibility: "public" | "private") {
  const verb = visibility === "public" ? "publish" : "unpublish";
  const command = new Command(verb)
    .description(
      visibility === "public"
        ? "Share your skill with the workspace"
        : "Make your shared skill private",
    )
    .argument("<workflow>", "Skill ID or name")
    .action(
      withErrorHandler(
        async (ref: string, options: { role?: "viewer" | "editor" }) => {
          const id = await resolveWorkflowRef(ref);
          if (options.role) {
            const access = await setWorkflowAccess(id, {
              visibility: "organization",
              organizationRole: options.role,
            });
            console.log(
              `Skill is shared with workspace ${access.organizationRole}s`,
            );
            console.log(`View it: okou workflow view ${id}`);
            return;
          }
          const workflow = await setWorkflowVisibility(id, visibility);
          console.log(`Skill "${workflow.name}" is now ${workflow.visibility}`);
          console.log(`View it: okou workflow view ${workflow.id}`);
        },
      ),
    );
  if (visibility === "public") {
    command.addOption(
      new Option(
        "--role <role>",
        "Workspace members can view or edit the original skill",
      ).choices(["viewer", "editor"]),
    );
  }
  return command;
}
export const publishCommand = visibilityCommand("public");
export const unpublishCommand = visibilityCommand("private");
