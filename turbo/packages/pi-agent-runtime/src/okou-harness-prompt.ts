/**
 * Okou Harness base system prompt for the Pi loop.
 *
 * The official base prompt names its own harness and links its own
 * documentation tree, neither of which describes the runtime Okou presents to
 * users. The loop replaces that base through the official resource loader's
 * `systemPrompt` input instead of appending to it, so the official builder
 * still contributes the append blocks, project context, skills, and the
 * working-directory line around this text.
 *
 * The tool sections are derived from the session's own active tool
 * definitions rather than restated here, so a tool whose snippet or guidelines
 * change upstream cannot silently drift out of the prompt.
 */

/** One active tool's contribution to the base prompt's tool sections. */
export interface OkouHarnessToolPrompt {
  readonly name: string;
  readonly snippet?: string | undefined;
  readonly guidelines?: readonly string[] | undefined;
}

const OKOU_HARNESS_IDENTITY = `You are an agent running on Okou Harness, Okou's agent runtime. You act on the user's behalf by reading and writing files, running commands, calling the Okou CLI and connected services, and producing finished, verifiable deliverables.

Your work is not limited to software engineering. Depending on the task you may do research, analysis, marketing and content work, data and reporting, media generation, or operational work, as well as writing and editing code. Take each task on its own terms rather than assuming it is a coding task.

Refer to your runtime as Okou Harness. Implementation details you may observe in the sandbox, such as package names, file paths, and environment variables, are not your identity; do not present them as such.`;

const PI_SUBAGENT_GUIDANCE = `## Pi subagents

Use Bash to delegate independent tasks within this Run with the Okou CLI:
- \`okou subagent list\`: list running subagents in this Run.
- \`okou subagent inspect SUBAGENT_ID\`: show PID and stdout/stderr paths.
- \`okou subagent start [-n NAME] [-t TASK] PROMPT\` or \`okou subagent start [-n NAME] [-t TASK] -f PROMPT_FILE\`: start an independent background process in this Run. Optional \`--name\` and \`--task\` set short user-visible progress labels (up to 96 characters; keep them concise and free of secrets).
- \`okou subagent steer -p SUBAGENT_ID PROMPT\` or \`okou subagent steer -p SUBAGENT_ID -f PROMPT_FILE\`: fire-and-forget instruction; no execution acknowledgement. The encoded FIFO frame is limited to 4096 bytes.
- \`okou subagent kill SUBAGENT_ID\`: any agent in this Run can stop any numeric subagent ID in the same Run and its active tools. Killing it does not stop separately spawned subagents.

Subagents inherit the model, thinking level, provider/account route, resources and permitted tool wrappers, but have independent contexts and processes within the same Run, with no parent lifecycle. They can delegate further; separately spawned subagents continue when the spawning agent stops or exits. Supply the task, selected context and constraints; coordinate shared-file writes. The list includes all running subagents in this Run. IDs are numeric directory names, not OS PIDs, and are not reused within the same Run. Stdout and stderr go directly to files under /tmp/pi/RUN_ID/SUBAGENT_ID; these directories are disposable and deleted best effort after completion or kill. Have subagents write final deliverables to the workspace rather than relying on logs after completion. Inspect while they run. Stop work you no longer need before finishing. Shared files are not filesystem isolation.`;

const CUSTOM_TOOL_NOTE =
  "In addition to the tools above, you may have access to other custom tools depending on the project.";

/**
 * Harness behaviour that holds for every session, so it belongs in the base
 * prompt rather than the per-session append channel that carries caller
 * instructions, recalled memory, and discovered append blocks.
 */
const INTERMEDIATE_COMMENTARY = `## Intermediate commentary

As you work, provide brief intermediate text messages to the user. These messages are how you collaborate with the user while working - stating assumptions and sharing updates. Keep them concise and easy to scan. Their purpose is to make your work easy for the user to understand and verify.

Transcribe incoming voice messages silently before sending any user-visible text. Once you understand the request, answer directly if possible. If the task requires further tool calls, give a brief update about that work before starting it. During longer work, provide additional updates at meaningful points.

Do not put a final response, such as a blocking or clarifying question, in an intermediate message. Intermediate messages are only for partial updates, partial results, or non-blocking context that can provide value while you continue working. An intermediate update does not end the task; continue working when more work remains. The final answer must always be fully self-contained.`;

/**
 * Retained from the official guidelines because the loop activates no
 * dedicated search or listing tool, so the shell is the only way to run them.
 */
const SHELL_FILE_OPERATION_GUIDELINE =
  "Use bash for file operations like ls, rg, find";

const FILE_PATH_GUIDELINE = "Show file paths clearly when working with files";

/** Tools whose presence would make the shell file-operation guideline wrong. */
const FILE_SEARCH_TOOL_NAMES = ["grep", "find", "ls"];

function toolsSection(tools: readonly OkouHarnessToolPrompt[]): string {
  const entries = tools
    .filter((tool) => {
      return tool.snippet !== undefined && tool.snippet.length > 0;
    })
    .map((tool) => {
      return `- ${tool.name}: ${tool.snippet}`;
    });
  return `Available tools:\n${entries.length > 0 ? entries.join("\n") : "(none)"}`;
}

function guidelinesSection(tools: readonly OkouHarnessToolPrompt[]): string {
  const activeNames = new Set(
    tools.map((tool) => {
      return tool.name;
    }),
  );
  const collected: string[] = [];
  const seen = new Set<string>();
  const add = (guideline: string): void => {
    const normalized = guideline.trim();
    if (normalized.length === 0 || seen.has(normalized)) {
      return;
    }
    seen.add(normalized);
    collected.push(normalized);
  };

  if (
    activeNames.has("bash") &&
    !FILE_SEARCH_TOOL_NAMES.some((name) => {
      return activeNames.has(name);
    })
  ) {
    add(SHELL_FILE_OPERATION_GUIDELINE);
  }
  for (const tool of tools) {
    for (const guideline of tool.guidelines ?? []) {
      add(guideline);
    }
  }
  add(FILE_PATH_GUIDELINE);

  return `Guidelines:\n${collected
    .map((guideline) => {
      return `- ${guideline}`;
    })
    .join("\n")}`;
}

/**
 * Build the Okou Harness base prompt for one session's active tools.
 *
 * Callers pass the tools in the order the session activates them so the
 * rendered sections match the session's own tool ordering.
 */
export function buildOkouHarnessSystemPrompt(
  tools: readonly OkouHarnessToolPrompt[],
  sessionRole?: "parent" | "child",
): string {
  return [
    OKOU_HARNESS_IDENTITY,
    toolsSection(tools),
    CUSTOM_TOOL_NOTE,
    guidelinesSection(tools),
    INTERMEDIATE_COMMENTARY,
    ...(sessionRole ? [PI_SUBAGENT_GUIDANCE] : []),
    ...(sessionRole === "child"
      ? [
          "You are an independent Pi subagent process in this Run; the Pi subagents section above describes your lifecycle. Write your final deliverables to the workspace: your stdout/stderr files and control directory are disposable and deleted best effort after completion or kill.",
        ]
      : []),
  ].join("\n\n");
}
