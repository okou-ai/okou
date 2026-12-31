import { workflowTerms } from "../../lib/workflow-terms";
import { workflowAsSkills } from "../../lib/okou-env";

const definition = workflowAsSkills()
  ? "A Skill defines what to do. An Automation defines when to run it.\nUse okou skill to manage Skills.\n"
  : "A workflow defines what to do. Each automation attached to it defines when to\nrun. ";

export const WORKFLOW_GUIDE = `${workflowTerms.label} setup

${definition}Saving instructions alone creates no schedule. Enabled recurring and event
automations can keep starting runs after this conversation.

Choose the target
- Resolve names with okou ${workflowTerms.command} list and inspect with okou ${workflowTerms.command} view
  <${workflowTerms.command}>. A private ${workflowTerms.noun} takes precedence over a shared namesake.
  Use an exact ID for a particular shared definition. Clarify ambiguous targets
  by name and purpose. Copy only on request. A private copy can include the
  caller's own automations, including enabled schedules. Other members'
  automations never transfer. Check the copy's automations before adding any.
- To save a conversation, summarize the reusable steps and confirm the name and
  instructions. For a clear built-in template, save a private draft first.
  Ask only for missing inputs. Defer connector setup until needed.
- Record inputs, output, recipients, permitted actions and approval gates. Keep
  uncertain actions draft-only. Confirm before broadening side effects. Ask
  before enabling or testing anything that sends messages, contacts customers,
  modifies production, spends money or deletes data.
- Use okou ${workflowTerms.command} create <name> or okou ${workflowTerms.command} edit <${workflowTerms.command}> with
  --instruction or --instruction-file. Use --dir only for supplementary files.
  The CLI supplies SKILL.md. Verify with okou ${workflowTerms.command} view <${workflowTerms.command}>.

Include a ${workflowTerms.noun} card
- On create or when editing instructions or files, pass --recap-file ./recap.json
  in the same command. Keep it outside --dir. Skip metadata and trigger changes.
- Summarize the complete ${workflowTerms.noun} in the user's language. On edit, keep the
  saved recap language unless asked otherwise. Preserve approvals and outputs
  in both the steps and bare Mermaid flowchart. Use only public connector slugs.
  Omit secrets, account details and private links. Example JSON:
  {"icon":"mail","steps":[{"title":"Review requests","connectors":["gmail"]},{"title":"Draft replies"}],"outputs":["Drafts"],"mermaid":"flowchart TD\\n  A[Review requests] --> B[Draft replies]"}
- Chat displays the saved card. Confirm briefly without repeating the diagram.

Manage automations
- A triggered run executes the existing instructions. Do not recreate the
  automation or change its scope unless explicitly requested.
- Only automate on request. Check okou ${workflowTerms.command} automation list <${workflowTerms.command}>
  first to avoid duplicates. Inspect one with okou ${workflowTerms.command} automation show <id>.
  Update the automation for timing or filter changes. Edit the ${workflowTerms.noun} for
  instruction changes, considering all attached automations.
- Confirm the trigger, scope and whether it should run. Read the applicable
  command for supported kinds, examples and filters before writing:
    okou ${workflowTerms.command} automation add --help
    okou ${workflowTerms.command} automation update --help
- Use cron for wall-clock schedules, once for one future time, loop for intervals.
  Resolve local dates and pass an explicit IANA timezone for cron or once.
  For an immediate test use the app's Run now control or, with agreement,
  schedule a single upcoming run. Explain when and where results will appear.
- chat-run-finished watches future matches in an owned thread, starts separate
  runs and persists. Disclose broad matches. Narrow Gmail by sender, recipient,
  cc, subject, body or label. Obtain explicit approval for every-inbound matching.
  Confirm the repository and event for GitHub, the intended calendar for Calendar,
  and the form edit-page URL for Forms. Keep webhook signing material private.
  Preserve creation-only secrets securely. Never include them in routine reports.
- If a kind cannot be updated, agree on replacement and avoid duplicate runs.
  Use disable/enable to pause/resume without losing settings. Confirm unclear
  impact before pausing critical jobs. Disable or remove only with explicit
  approval. Confirm the deletion target: automation rm removes one trigger,
  ${workflowTerms.command} delete removes the definition and its attached automations.
- For authorization failures stop the blocked action, diagnose with
  okou connector check and follow the platform permission flow.

Verify and report
- Re-read list after a change and show for a remaining automation. If model
  lookup failed after a write, inspect the existing automation before retrying.
  Last and next run summaries are not full history.
- Report the name, behavior, enabled state, next run and safety limits plainly.
  For a new automation include its thread's current friendly model name when
  available. It can change. Omit IDs, JSON, cron and logs unless requested.`;
