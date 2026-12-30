import { spawnSync } from "node:child_process";

import chalk from "chalk";
import { Command, Option } from "commander";
import {
  BROWSER_IDLE_LEASE_MINUTES,
  type BrowserSession,
} from "@okouai/api-contracts/contracts/browser";
import { runnerBrowserCreateInputSchema } from "@okouai/api-contracts/contracts/runner-browser";
import {
  BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH,
  BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH,
  BROWSER_USER_ACTION_MAX_FIELDS,
  BROWSER_USER_ACTION_MAX_KEY_LENGTH,
  BROWSER_USER_ACTION_MAX_LABEL_LENGTH,
  BROWSER_USER_ACTION_MAX_REASON_LENGTH,
  BROWSER_USER_ACTION_MAX_TITLE_LENGTH,
  browserUserActionCreateRequestSchema,
  browserUserActionFieldKindSchema,
  browserUserActionGroupedFieldKindSchema,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  NEVER,
  array,
  boolean,
  object,
  string,
  type infer as zInfer,
} from "zod";
import type { $ZodIssue } from "zod/v4/core";

import {
  createBrowserUserAction,
  getCurrentBrowser,
  leaseBrowser,
  type BrowserUserActionCreateResponse,
} from "../../lib/api/domains/browser";
import {
  ApiRequestError,
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  attachChrome,
  profilesCommand,
  chromeTabsCommand,
  internalChromeCommand,
  type ChromeOptions,
} from "./chrome";
import { chromePluginCommand } from "./chrome-plugin";
import { launchBrowserBridge } from "./bridge";
import { captureBrowserInputTargets } from "./browser-user-action-capture";
import { BrowserInputRequestError } from "./browser-input-request-error";
import { getConnectedEmailLoginGuidance } from "./connected-email-login";
import {
  createBrowserViaRpc,
  diagnoseBrowserViaRpc,
  restartBrowserViaRpc,
  useBrowserViaRpc,
  type AttachedBrowser,
} from "./rpc";
import { formatLinkInstruction } from "../shared/action-link-instruction";
import {
  browserTabCommand,
  DEFAULT_AGENT_BROWSER_SESSION,
} from "./browser-tab";
const BROWSER_INPUT_TARGET_MAX_LENGTH = 2048;
const MAC_COMPUTER_USE_GUIDANCE =
  "For explicit Computer Use or foreground Chrome, follow okou remote guide on the requested Mac without querying profiles. Verify Computer Control and the exact device, profile, tab and account. Never substitute targets or bypass a denial.";
const BROWSER_INPUT_GUIDANCE =
  "When the user needs to provide a username, password, one-time code or other private value, read `okou browser input-request --help` first. Use the native Okou form to fill the matching fields. Keep secrets out of chat and commands. Ask the user to take over only if native input is unsupported or unavailable.";
const BROWSER_ACTION_NEXT_STEP = formatLinkInstruction({
  target: "the exact action URL",
  callback: true,
  note: "You must stop using the Browser in this turn.",
});

const localTarget = string().trim().min(1).max(BROWSER_INPUT_TARGET_MAX_LENGTH);
const browserInputFieldOptionSchema = object({
  key: string().trim().min(1).max(BROWSER_USER_ACTION_MAX_KEY_LENGTH),
  label: string().trim().min(1).max(BROWSER_USER_ACTION_MAX_LABEL_LENGTH),
  description: string()
    .trim()
    .max(BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH)
    .optional(),
  fieldKind: browserUserActionFieldKindSchema,
  required: boolean(),
  target: localTarget.optional(),
  targets: array(localTarget)
    .min(2)
    .max(BROWSER_USER_ACTION_MAX_FIELDS)
    .optional(),
})
  .strict()
  .transform(({ target, targets, ...field }, context) => {
    if (target !== undefined && targets === undefined) {
      return { ...field, targets: [target] };
    }
    if (
      target === undefined &&
      targets &&
      browserUserActionGroupedFieldKindSchema.safeParse(field.fieldKind).success
    ) {
      return { ...field, targets };
    }
    context.addIssue({
      code: "custom",
      path: ["targets"],
      message: "Invalid target selection",
    });
    return NEVER;
  });

const browserInputFieldsOptionSchema = array(browserInputFieldOptionSchema)
  .min(1)
  .max(BROWSER_USER_ACTION_MAX_FIELDS)
  .superRefine((fields, context) => {
    // Zod skips target normalization on fields with string validation errors.
    if (context.issues.length > 0) {
      return;
    }
    const keys = new Set<string>();
    let count = 0;
    for (const [index, field] of fields.entries()) {
      count += field.targets.length;
      if (count > BROWSER_USER_ACTION_MAX_FIELDS) {
        context.addIssue({
          code: "custom",
          path: [index, "targets"],
          message: "Too many controls",
        });
        return;
      }
      if (keys.has(field.key)) {
        context.addIssue({
          code: "custom",
          message: "Browser input field keys must be unique",
          path: [index, "key"],
        });
      }
      keys.add(field.key);
    }
  });

type BrowserInputFieldOption = zInfer<typeof browserInputFieldOptionSchema>;

interface NewOptions {
  readonly name: string;
  readonly json?: boolean;
}

interface OutputOptions {
  readonly json?: boolean;
}

interface InputRequestOptions extends OutputOptions {
  readonly title?: string;
  readonly reason?: string;
  readonly callbackPrompt?: string;
  readonly field: readonly string[];
}

function collectInputField(
  value: string,
  previous: readonly string[],
): readonly string[] {
  return [...previous, value];
}

function inputFieldErrorReason(issue: $ZodIssue | undefined): string {
  switch (issue?.path[1]) {
    case "key":
      return issue.code === "custom"
        ? "key must be unique"
        : `key must be 1-${BROWSER_USER_ACTION_MAX_KEY_LENGTH} characters`;
    case "label":
      return `label must be 1-${BROWSER_USER_ACTION_MAX_LABEL_LENGTH} characters`;
    case "description":
      return `description must be at most ${BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH} characters`;
    case "fieldKind":
      return `fieldKind must be ${browserUserActionFieldKindSchema.options.join(", ")}`;
    case "required":
      return "required must be true or false";
    case "target":
      return `target must be 1-${BROWSER_INPUT_TARGET_MAX_LENGTH} characters`;
    case "targets": {
      const slot = issue.path[2];
      return typeof slot === "number"
        ? `targets[${slot}] must be a string of 1-${BROWSER_INPUT_TARGET_MAX_LENGTH} characters`
        : `use one target or, for text and one_time_code, at least two targets (up to ${BROWSER_USER_ACTION_MAX_FIELDS} controls total)`;
    }
    default:
      return `provide 1-${BROWSER_USER_ACTION_MAX_FIELDS} fields with only supported properties`;
  }
}

function parseInputFields(
  values: readonly string[],
): readonly BrowserInputFieldOption[] {
  const decoded: unknown[] = [];
  for (const [index, value] of values.entries()) {
    try {
      decoded.push(JSON.parse(value));
    } catch {
      throw new BrowserInputRequestError(
        "BROWSER_INPUT_INVALID_FIELD",
        `--field ${index + 1} must be valid JSON`,
        `Correct --field ${index + 1} and rerun input-request.`,
      );
    }
  }
  const fields = browserInputFieldsOptionSchema.safeParse(decoded);
  if (!fields.success) {
    const issue = fields.error.issues[0];
    const index = issue?.path[0];
    const position = typeof index === "number" ? index + 1 : null;
    const location = position === null ? "--field" : `--field ${position}`;
    throw new BrowserInputRequestError(
      "BROWSER_INPUT_INVALID_FIELD",
      `${location}: ${inputFieldErrorReason(issue)}`,
      position === null
        ? "Correct the --field options and rerun input-request."
        : `Correct --field ${position} and rerun input-request.`,
    );
  }
  return fields.data;
}

function invalidRequest(message: string): BrowserInputRequestError {
  return new BrowserInputRequestError(
    "BROWSER_INPUT_INVALID_REQUEST",
    message,
    "Correct the command options and rerun input-request.",
  );
}

function apiInputRequestError(
  error: ApiRequestError,
): BrowserInputRequestError {
  const code = /^[A-Z][A-Z0-9_]{0,79}$/u.test(error.code)
    ? error.code
    : "BROWSER_INPUT_API_ERROR";
  if (code === "UNAUTHORIZED") {
    return new BrowserInputRequestError(
      code,
      "The run token is missing, invalid, or expired",
      "Start a current Okou chat run with a valid run token.",
    );
  }
  if (code === "FORBIDDEN") {
    return new BrowserInputRequestError(
      code,
      "Browser native input is not enabled or this run is not allowed to use it",
      "Use direct Browser takeover or ask the team to enable native input for this account.",
    );
  }
  if (code === "BROWSER_USER_ACTION_RUN_REQUIRED") {
    return new BrowserInputRequestError(
      code,
      error.message,
      "Create the request during an active Chat Run.",
    );
  }
  if (code === "BAD_REQUEST") {
    return new BrowserInputRequestError(
      code,
      "The Browser input request was rejected before creation",
      "Use a current run token and check the command options.",
    );
  }
  if (code === "BROWSER_USER_ACTION_NOT_FOUND") {
    return new BrowserInputRequestError(
      code,
      "The active run or Browser changed before the request was saved",
      "Inspect the current Browser in an active chat run and create a new request.",
    );
  }
  if (code === "BROWSER_USER_ACTION_BROWSER_NOT_LIVE") {
    return new BrowserInputRequestError(
      code,
      error.message,
      "Run `okou browser use`, inspect the live page, then capture the controls again.",
    );
  }
  if (
    code === "BROWSER_USER_ACTION_PAGE_TARGET_NOT_FOUND" ||
    code === "BROWSER_USER_ACTION_BACKEND_NODE_NOT_FOUND"
  ) {
    return new BrowserInputRequestError(
      code,
      error.message,
      "Inspect the current Browser page and recapture the changed target.",
    );
  }
  if (code === "BROWSER_USER_ACTION_UNSUPPORTED_PAGE") {
    return new BrowserInputRequestError(
      code,
      error.message,
      "Open an HTTP or HTTPS page in the Browser and recapture its controls, or hand the Browser to the user.",
    );
  }
  if (code === "BROWSER_USER_ACTION_UNSUPPORTED_CONTROL") {
    return new BrowserInputRequestError(
      code,
      error.message,
      "Choose a supported control and matching fieldKind, or hand the Browser to the user.",
    );
  }
  if (code === "BROWSER_USE_TIMEOUT" || code === "BROWSER_USE_CAPACITY") {
    return new BrowserInputRequestError(
      code,
      code === "BROWSER_USE_TIMEOUT"
        ? "The managed Browser inspection timed out"
        : "Managed Browser capacity is temporarily unavailable",
      "Check that the Browser is live, then retry this request once.",
      true,
    );
  }
  if (code === "BROWSER_USE_AUTH_ERROR") {
    return new BrowserInputRequestError(
      code,
      "Managed Browser provider authentication failed",
      "Stop this request and ask the Okou team to check the Browser provider.",
    );
  }
  if (code === "BROWSER_USE_NOT_CONFIGURED") {
    return new BrowserInputRequestError(
      code,
      "Managed Browser access is not configured",
      "Stop this request and ask the Okou team to configure managed Browser access.",
    );
  }
  if (code === "BROWSER_USE_OUTPUT_TOO_LARGE") {
    return new BrowserInputRequestError(
      code,
      "The managed Browser provider response exceeded the supported size",
      "Stop this request and ask the Okou team to inspect the Browser provider response.",
    );
  }
  if (
    code === "BROWSER_USE_ERROR" ||
    code === "BROWSER_USER_ACTION_PROVIDER_ERROR"
  ) {
    return new BrowserInputRequestError(
      code,
      "The managed Browser could not complete target validation",
      "Check the Browser status; ask the Okou team for help if it remains unavailable.",
    );
  }
  return new BrowserInputRequestError(
    code,
    `Browser input request failed (HTTP ${error.status})`,
    "Inspect the error code and current Browser state before trying again.",
  );
}

function renderInputRequestError(
  error: unknown,
  options: InputRequestOptions,
): boolean {
  const failure =
    error instanceof BrowserInputRequestError
      ? error
      : error instanceof ApiRequestError
        ? apiInputRequestError(error)
        : new BrowserInputRequestError(
            "BROWSER_INPUT_REQUEST_FAILED",
            "Browser input request failed unexpectedly",
            "Inspect the Browser state or ask the Okou team for help.",
          );
  if (options.json) {
    console.error(
      JSON.stringify({
        error: {
          code: failure.code,
          message: failure.message,
          nextAction: failure.nextAction,
          retryable: failure.retryable,
        },
      }),
    );
  } else {
    console.error(chalk.red(`✗ ${failure.code}: ${failure.message}`));
    console.error(chalk.dim(`  Next: ${failure.nextAction}`));
  }
  return true;
}

function renderBrowserUserAction(
  response: BrowserUserActionCreateResponse,
  options: OutputOptions,
  loginGuidance: string | undefined,
): void {
  if (options.json) {
    console.log(
      JSON.stringify({
        actionUrl: response.actionUrl,
        nextAction: BROWSER_ACTION_NEXT_STEP,
        ...(loginGuidance ? { loginGuidance } : {}),
      }),
    );
    return;
  }
  console.log(chalk.green("✓ Browser handoff ready"));
  console.log(response.actionUrl);
  console.log(chalk.dim(BROWSER_ACTION_NEXT_STEP));
  if (loginGuidance) console.log(loginGuidance);
}

function browserJson(
  browser: BrowserSession,
): Omit<BrowserSession, "liveUrl" | "window"> {
  const { liveUrl: _liveUrl, window: _window, ...safeBrowser } = browser;
  return safeBrowser;
}

function connectAgentBrowser(cdpUrl: string, sessionName: string): void {
  // The shared proxy already exposes existing owned pages; connecting must not
  // pin by creating another tab.
  const result = spawnSync(
    "agent-browser",
    ["--session", sessionName, "--no-pin-tab", "connect", cdpUrl],
    { stdio: "ignore", timeout: 30_000 },
  );
  if (result.error) {
    throw new Error("Could not start agent-browser");
  }
  if (result.status !== 0) {
    throw new Error(
      `agent-browser connect exited with status ${result.status ?? "unknown"}`,
    );
  }
}

function reclaimNotice(browser: Pick<BrowserSession, "idleExpiresAt">): string {
  return browser.idleExpiresAt
    ? `Okou reclaims this browser at ${browser.idleExpiresAt} unless it is used or leased again`
    : "This browser has no live window to reclaim";
}

function renderBrowser(browser: BrowserSession): void {
  console.log(`${browser.name} · ${browser.status}`);
  console.log(chalk.dim(`  Thread ID: ${browser.threadId}`));
  console.log(chalk.dim(`  ${reclaimNotice(browser)}`));
  console.log(`  ${browser.viewerUrl}`);
}

async function attachBrowser(
  browser: AttachedBrowser,
  options: OutputOptions,
  loginGuidance: string | undefined,
): Promise<void> {
  const sessionName = DEFAULT_AGENT_BROWSER_SESSION;
  const bridge = await launchBrowserBridge();
  try {
    connectAgentBrowser(bridge.endpoint, sessionName);
    bridge.detach();
  } catch (error) {
    await bridge.stop();
    throw error;
  }
  if (options.json) {
    console.log(
      JSON.stringify({
        browser,
        agentBrowserSession: sessionName,
        inputGuidance: BROWSER_INPUT_GUIDANCE,
        ...(loginGuidance ? { loginGuidance } : {}),
      }),
    );
    return;
  }
  console.log(chalk.green("✓ Managed browser ready"));
  console.log(chalk.dim(`  agent-browser session: ${sessionName}`));
  console.log(chalk.dim(`  ${reclaimNotice(browser)}`));
  console.log(BROWSER_INPUT_GUIDANCE);
  console.log(`[Open live browser](${browser.viewerUrl})`);
  if (loginGuidance) console.log(loginGuidance);
}

const useCommand = new Command()
  .name("use")
  .description(
    "Create, reuse, or resume this thread's browser, attach it to agent-browser, and extend its lease",
  )
  .option(
    "--connection-id <id>",
    "Use Chrome on this specific Mac with Computer Control",
  )
  .option("--profile-id <id>", "Explicit Chrome profile from browser profiles")
  .option("--tab <id>", "Bind an existing tab from browser tabs")
  .option(
    "--new-tab",
    "Open a background tab in the selected profile (default on Mac)",
  )
  .option(
    "--title <title>",
    "Short, non-sensitive task name for a new Chrome tab group. Omit the Okou prefix.",
  )
  .option("--json", "Print machine-readable output without connection secrets")
  .addHelpText(
    "after",
    `\nNotes:
  - Default to Cloud Browser unless the user targets a Mac or hands off a tab.
  - ${MAC_COMPUTER_USE_GUIDANCE}
  - When no method is specified for Mac Chrome, prefer the extension. If only GUI control is available before any page action, use it only with foreground permission on the same verified target. Honor background-only requests. Ask if unclear.
  - For the extension, use browser profiles --connection-id <id> --json, then --connection-id and --profile-id together.
  - For multiple profiles, attach each independently and use its returned agentBrowserSession. Never use an alias alone to verify an account. To operate an existing tab, choose a unique target with browser tabs or ask the user to pick it in the extension.
  - For extension-bound tabs, use agent-browser --session <returned session> for page operations, including screenshot. Start with snapshot -i and verify effects. Leave private input to the user. Release the session on takeover or completion.
  - Stop on cancellation, takeover or loss of access. Never replay an uncertain write with any tool. Keep secrets out of commands.

Cloud Browser only
  - The browser outlives this run; the user can keep working in it from the viewer link
  - Okou reclaims it after ${BROWSER_IDLE_LEASE_MINUTES} idle minutes
  - \`okou browser use\` restores a reclaimed browser's login profile and reopens saved tab URLs when possible
  - Browser Use credentials and connection URLs are never printed
  - Shared Browser tools show this chat's tabs and keep new pages in this chat automatically
  - Reuse a suitable tab. Close only tabs you opened that have no unsaved work and are no longer needed.
  - Tab list shows safe origins without full URLs or titles
  - Chats use a shared Browser profile: cookies and localStorage include login/logout changes; each chat has its own window and tabs
  - After attachment use okou browser tab list and okou browser tab select <id>. Confirm the current page from non-sensitive evidence before any input, navigation or submission. An origin alone is insufficient.
  - Tab IDs are valid only for the current agent-browser attachment. Safe tab metadata cannot distinguish same-origin pages; stop if the intended page is ambiguous
  - Never use raw agent-browser tab list or tab <id> commands: they may contain full URLs, OAuth parameters, or titles
  - Use agent-browser --session ${DEFAULT_AGENT_BROWSER_SESSION} for operations. Extend an idle session with okou browser lease.
  - After an input callback the fields were filled, not submitted. Submit at most once if still needed and check the result. Never replay uncertain input.`,
  )
  .action(
    withErrorHandler(async (options: ChromeOptions) => {
      if (
        options.connectionId !== undefined ||
        options.profileId !== undefined ||
        options.tab !== undefined ||
        options.title !== undefined ||
        options.newTab
      ) {
        await attachChrome(options, connectAgentBrowser);
        return;
      }
      const loginGuidance = await getConnectedEmailLoginGuidance(
        DEFAULT_AGENT_BROWSER_SESSION,
      );
      await attachBrowser(await useBrowserViaRpc(), options, loginGuidance);
    }),
  );

const leaseCommand = new Command()
  .name("lease")
  .description(
    `Keep this thread's live browser for another ${BROWSER_IDLE_LEASE_MINUTES} minutes`,
  )
  .option("--json", "Print machine-readable output")
  .action(
    withErrorHandler(async (options: OutputOptions) => {
      const browser = await leaseBrowser();
      if (options.json) {
        console.log(JSON.stringify({ browser: browserJson(browser) }));
        return;
      }
      console.log(chalk.green("✓ Managed browser lease extended"));
      console.log(chalk.dim(`  ${reclaimNotice(browser)}`));
    }),
  );

const diagnoseCommand = new Command()
  .name("diagnose")
  .description("Read the last recorded Browser proxy exit in this Run")
  .option("--json", "Print machine-readable output")
  .action(
    withErrorHandler(async (options: OutputOptions) => {
      const lastProxyExit = await diagnoseBrowserViaRpc();
      if (options.json) {
        console.log(JSON.stringify({ lastProxyExit }));
      } else if (lastProxyExit) {
        const { closedAt, instanceId, reason, closeCode } = lastProxyExit;
        console.log(
          `Browser proxy closed at ${closedAt} for instance ${instanceId}: ${reason}${closeCode === undefined ? "" : ` (WebSocket ${closeCode})`}`,
        );
      } else {
        console.log("No Browser proxy exit was recorded in this Run.");
      }
    }),
  );

const restartCommand = new Command()
  .name("restart")
  .description(
    "Restart an unresponsive shared Browser instance and reconnect this chat. This interrupts all chats using your Browser in this workspace.",
  )
  .option("--json", "Print machine-readable output without connection secrets")
  .addHelpText(
    "after",
    `\nOnly restart if the shared instance remains unresponsive after a fresh okou browser use attempt. A single tab crash or expired lease is insufficient. All chats may lose unsaved changes. If reopening fails after a confirmed stop, use okou browser use. Revalidate the page before resuming.`,
  )
  .action(
    withErrorHandler(async (options: OutputOptions) => {
      const current = await getCurrentBrowser();
      if (current.status !== "active") {
        throw new Error(
          "No active Browser instance to restart. Run `okou browser use` to open it.",
        );
      }
      await restartBrowserViaRpc(current.window.instanceId);
      try {
        await attachBrowser(await useBrowserViaRpc(), options, undefined);
      } catch (error) {
        console.error(
          chalk.dim(
            "The old Browser stopped. Run `okou browser use` to reconnect.",
          ),
        );
        throw error;
      }
    }),
  );

const newCommand = new Command()
  .name("new")
  .description("Open this chat's named Browser and attach it to agent-browser")
  .addOption(new Option("--name <name>", "Browser name").default("browser"))
  .option("--json", "Print machine-readable output without connection secrets")
  .action(
    withErrorHandler(async (options: NewOptions) => {
      const request = runnerBrowserCreateInputSchema.parse({
        name: options.name,
      });
      const loginGuidance = await getConnectedEmailLoginGuidance(
        DEFAULT_AGENT_BROWSER_SESSION,
      );
      await attachBrowser(
        await createBrowserViaRpc(request),
        options,
        loginGuidance,
      );
    }),
  );

const statusCommand = new Command()
  .name("status")
  .description("Show the current thread browser status")
  .option("--json", "Print machine-readable output")
  .action(
    withErrorHandler(async (options: OutputOptions) => {
      const browser = await getCurrentBrowser();
      if (options.json) {
        console.log(JSON.stringify({ browser: browserJson(browser) }));
        return;
      }
      renderBrowser(browser);
    }),
  );

const viewCommand = new Command()
  .name("view")
  .description("Print the current thread browser's authenticated viewer link")
  .addHelpText(
    "after",
    `\nNotes:
  - Direct Browser takeover is a last resort for unsupported or unavailable input. Return the exact okou browser view URL, explain the step, ask for a chat reply when finished or blocked, and stop using the Browser in this turn
  - An explicit user request to view the Browser is not a takeover; sharing the current view URL is fine`,
  )
  .action(
    withErrorHandler(async () => {
      console.log((await getCurrentBrowser()).viewerUrl);
    }),
  );

const inputRequestCommand = new Command()
  .name("input-request")
  .description(
    "Create a native Okou form for exact controls in the attached Cloud Browser",
  )
  .option("--title <text>", "Required user-facing title for this input request")
  .option(
    "--reason <text>",
    "Required explanation of why the current task needs this input",
  )
  .option(
    "--callback-prompt <text>",
    "Required message that starts the next round after values are applied",
  )
  .option(
    "--field <json>",
    "Field metadata and local target or ordered targets; repeat for every field",
    collectInputField,
    [] as string[],
  )
  .option("--json", "Print machine-readable output")
  .addHelpText(
    "after",
    `\nExamples:
  Request login credentials:  okou browser input-request --title "Sign in to download invoices" --reason "The website requires sign-in to access the requested invoices" --field '{"key":"username","label":"Email","fieldKind":"username","required":true,"target":"@e1"}' --field '{"key":"password","label":"Password","fieldKind":"password","required":true,"target":"@e2"}' --callback-prompt "Continue sign-in on the existing page after native input"
  Request a one-time code:    okou browser input-request --title "Verify sign-in to download invoices" --reason "The website requires a verification code before I can access the requested invoices" --field '{"key":"code","label":"Verification code","fieldKind":"one_time_code","required":true,"target":"@e3"}' --callback-prompt "Continue on the existing verification page after native input"
  Request a split code:       okou browser input-request --title "Verify sign-in" --reason "The website requires an email verification code" --field '{"key":"code","label":"Verification code","fieldKind":"one_time_code","required":true,"targets":["@e1","@e2","@e3","@e4","@e5","@e6"]}' --callback-prompt "Continue on the existing verification page after native input"
  Request a number:           okou browser input-request --title "Choose the order quantity" --reason "The website needs your quantity before I can prepare the order" --field '{"key":"quantity","label":"Quantity","fieldKind":"number","required":false,"target":"@e2"}' --callback-prompt "Continue after the user enters a quantity"
  Request a native slider:    okou browser input-request --title "Choose the level" --reason "Confirm the website's level setting before I continue" --field '{"key":"level","label":"Level","fieldKind":"range","required":true,"target":"@e2"}' --callback-prompt "Continue after the user confirms the slider"
  Request a native color:     okou browser input-request --title "Choose a brand color" --reason "The website needs your color choice to finish the design" --field '{"key":"color","label":"Color","fieldKind":"color","required":true,"target":"@e2"}' --callback-prompt "Continue after the user chooses a color"
  Request a native select:    okou browser input-request --title "Choose a delivery region" --reason "The website needs your region to calculate delivery options" --field '{"key":"region","label":"Region","fieldKind":"select","required":true,"target":"@e3"}' --callback-prompt "Continue after the user chooses a region"
  Request a checkbox:         okou browser input-request --title "Confirm the website terms" --reason "The website requires your confirmation before I can continue the requested task" --field '{"key":"consent","label":"Consent","fieldKind":"checkbox","required":true,"target":"@e4"}' --callback-prompt "Continue after the user confirms the checkbox"
  Request a radio group:      okou browser input-request --title "Choose a delivery method" --reason "The website needs your delivery choice to prepare the order" --field '{"key":"delivery","label":"Delivery","fieldKind":"radio","required":true,"target":"@e5"}' --callback-prompt "Continue after the user chooses a delivery option"
  Request a local file:       okou browser input-request --title "Provide the application document" --reason "The website needs your document to complete the application" --field '{"key":"document","label":"Document","fieldKind":"file","required":true,"target":"@e6"}' --callback-prompt "Continue after the user chooses a website file"

Notes:
  - Input selectors and refs are resolved locally and are never sent to the API
  - For one code split across real single-character inputs, use one field with ordered targets in page order (text or one_time_code, when enabled). Use target for a single input even if it looks like several boxes. Keep unrelated fields separate. Limit the request to ${BROWSER_USER_ACTION_MAX_FIELDS} controls total.
  - Resolving an @eN ref focuses it but never types, clicks, or submits the website form
  - input-request failures identify a safe error code, affected --field position when known, and next action
  - input-request --json errors are one JSON object on stderr and exit nonzero
  - Every input-request requires --title and --reason in the user's language: identify the task and explain why the website needs their input. Use field description for account, format, or code-source details you have verified; never include secret values in this metadata
  - When native input is enabled, prefer input-request for user-held values in supported exact controls, including passwords and one-time codes; use agent-browser for ordinary form values
  - Never place credentials or codes in chat, CLI arguments or the callback prompt. If a target goes stale, inspect and recapture it once where safe.
  - After input-request succeeds, return its exact URL and run no later Browser command in this turn; on callback, use safe tab list/select to find the existing page before submitting at most once, then verify the website's result
  - Filling a field does not submit the form or establish login. For unsupported controls or unavailable input see okou browser view --help.`,
  )
  .action(
    withErrorHandler(async (options: InputRequestOptions) => {
      const fields = parseInputFields(options.field);
      const title = options.title?.trim() ?? "";
      const reason = options.reason?.trim() ?? "";
      if (
        title.length === 0 ||
        title.length > BROWSER_USER_ACTION_MAX_TITLE_LENGTH
      ) {
        throw invalidRequest(
          `--title must be 1-${BROWSER_USER_ACTION_MAX_TITLE_LENGTH} characters`,
        );
      }
      if (
        reason.length === 0 ||
        reason.length > BROWSER_USER_ACTION_MAX_REASON_LENGTH
      ) {
        throw invalidRequest(
          `--reason must be 1-${BROWSER_USER_ACTION_MAX_REASON_LENGTH} characters`,
        );
      }
      const callbackPrompt = options.callbackPrompt ?? "";
      if (
        callbackPrompt.trim().length === 0 ||
        callbackPrompt.trim().length >
          BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH
      ) {
        throw invalidRequest(
          `--callback-prompt must be 1-${BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH} characters`,
        );
      }
      if (
        fields.some((field) => {
          return field.targets.length > 1;
        })
      ) {
        const client = initClient(
          featureSwitchesContract,
          await getClientConfig(),
        );
        const result = await client.enabled({});
        if (result.status !== 200) {
          handleError(
            result,
            "Unable to check grouped Browser input availability.",
          );
        }
        if (
          !result.body.enabled.includes(FeatureSwitchKey.BrowserInputTargets)
        ) {
          throw new BrowserInputRequestError(
            "BROWSER_INPUT_TARGETS_DISABLED",
            "Grouped Browser inputs are disabled",
            "Request each control separately with target.",
          );
        }
      }
      const loginGuidance = fields.some((field) => {
        return ["username", "password", "one_time_code"].includes(
          field.fieldKind,
        );
      })
        ? await getConnectedEmailLoginGuidance(DEFAULT_AGENT_BROWSER_SESSION)
        : undefined;
      const captured = await captureBrowserInputTargets(
        DEFAULT_AGENT_BROWSER_SESSION,
        fields.map((field) => {
          return field.targets;
        }),
      );
      const request = browserUserActionCreateRequestSchema.safeParse({
        kind: "input",
        title,
        reason,
        callbackPrompt,
        pageTargetId: captured.pageTargetId,
        fields: fields.map((field, index) => {
          const backendNodeIds = captured.backendNodeIds[index];
          if (!backendNodeIds) {
            throw invalidRequest("A Browser field target was not captured");
          }
          return {
            key: field.key,
            label: field.label,
            ...(field.description === undefined
              ? {}
              : { description: field.description }),
            fieldKind: field.fieldKind,
            required: field.required,
            ...(backendNodeIds.length === 1
              ? { backendNodeId: backendNodeIds[0] }
              : { backendNodeIds }),
          };
        }),
      });
      if (!request.success) {
        throw invalidRequest(
          "Captured Browser input request metadata is invalid",
        );
      }
      renderBrowserUserAction(
        await createBrowserUserAction(request.data),
        options,
        loginGuidance,
      );
    }, renderInputRequestError),
  );

export const browserCommand = new Command()
  .name("browser")
  .description("Use a managed remote browser through agent-browser")
  .addCommand(useCommand)
  .addCommand(profilesCommand)
  .addCommand(chromeTabsCommand)
  .addCommand(chromePluginCommand, { hidden: true })
  .addCommand(internalChromeCommand, { hidden: true })
  .addCommand(restartCommand)
  .addCommand(leaseCommand)
  .addCommand(diagnoseCommand)
  .addCommand(newCommand)
  .addCommand(statusCommand)
  .addCommand(viewCommand)
  .addCommand(browserTabCommand)
  .addCommand(inputRequestCommand)
  .addHelpText(
    "after",
    `
Examples:
  Manage Mac Chrome profile:  agent-browser plugin run okou help
  Attach a Mac Chrome tab:    okou browser use --help
  Use Cloud Browser:          okou browser use
  Inspect Cloud Browser tabs: okou browser tab list
  Select a Cloud Browser tab: okou browser tab select t2
  Operate that tab:           agent-browser --session ${DEFAULT_AGENT_BROWSER_SESSION} snapshot -i

Notes:
  - ${MAC_COMPUTER_USE_GUIDANCE}
  - Chrome profile operations use the selected Mac's Desktop Computer Control grant. Start with agent-browser plugin run okou help.
  - Before attaching read okou browser use --help. Tab IDs expire. Confirm the intended page from non-sensitive evidence before acting.

Cloud Browser only
  - Chats use a shared Browser profile: cookies and localStorage span chats, but windows are separate. Prefer an existing suitable tab. Keep tabs with unsaved work.
  - For user-held values read okou browser input-request --help before requesting input. Keep credentials and codes out of chat and commands. Use agent-browser for ordinary values.
  - For passkeys or unsupported controls see okou browser view --help. Viewing alone does not transfer control.
  - For a refused loopback connection check okou browser diagnose --json before reconnecting. A prior exit may be unrelated. See okou browser restart --help before any restart.`,
  );
