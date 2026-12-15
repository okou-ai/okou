import { randomUUID } from "node:crypto";
import { mkdir, rename, rm, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  phoneUseContract,
  phoneActionSchema,
  phoneOperationSchema,
  type PhoneAction,
} from "@okouai/api-contracts/contracts/phone-use";
import { getClientConfig, handleError } from "../lib/api/core/client-factory";
import { withErrorHandler } from "../lib/command/with-error-handler";
import {
  createRealtimeNotifier,
  waitForRealtimeChange,
  type RealtimeNotifier,
} from "../lib/realtime-notifier";

const connectionIdSchema = uuid();

interface PhoneOperationOptions {
  id?: string;
  wait?: string;
  output?: string;
  connectionId?: string;
}

async function client() {
  return initClient(phoneUseContract, await getClientConfig());
}
async function readOperation(
  operationId: string,
  realtime = false,
  signal?: AbortSignal,
) {
  const api = await client();
  const response = await api.get({
    params: { operationId },
    query: realtime ? { realtime: "true" } : {},
    fetchOptions: { signal },
  });
  if (response.status !== 200)
    handleError(response, "Could not read Phone Use operation");
  return response.body;
}
async function inspect(operationId: string, output?: string) {
  return renderOperation(await readOperation(operationId), output);
}
async function renderOperation(
  operation: Awaited<ReturnType<typeof readOperation>>,
  output?: string,
) {
  operation = phoneOperationSchema.parse(operation);
  const operationId = operation.id;
  const api = await client();
  if (output && operation.status === "succeeded") {
    const screenshot = await api.screenshot({ params: { operationId } });
    if (screenshot.status === 200) {
      const url = new URL(screenshot.body.url);
      if (url.protocol !== "https:") throw new Error("Invalid screenshot URL");
      const image = await fetch(url, {
        redirect: "error",
        signal: AbortSignal.timeout(15_000),
      });
      if (!image.ok)
        throw new Error(`Screenshot download failed: ${image.status}`);
      const bytes = new Uint8Array(await image.arrayBuffer());
      if (bytes.length > 6_000_000)
        throw new Error("Screenshot exceeds size limit");
      const dir = resolve(output);
      await mkdir(dir, { recursive: true, mode: 0o700 });
      const path = join(dir, `${operationId}.png`);
      const temporary = join(dir, `.${operationId}.${randomUUID()}.tmp`);
      try {
        await writeFile(temporary, bytes, { mode: 0o600, flag: "wx" });
        await rename(temporary, path);
      } finally {
        await rm(temporary, { force: true });
      }
      console.log(
        JSON.stringify({ ...operation, screenshotPath: path }, null, 2),
      );
      return operation;
    } else if (screenshot.status !== 404)
      handleError(screenshot, "Could not download screenshot");
  }
  console.log(JSON.stringify(operation, null, 2));
  return operation;
}
async function execute(action: PhoneAction, options: PhoneOperationOptions) {
  const wait = Number(options.wait ?? "30");
  if (!Number.isFinite(wait) || wait < 0 || wait > 45)
    throw new Error("--wait must be between 0 and 45 seconds");
  const operationId = options.id ?? randomUUID();
  // Print the identity before the request so uncertain transport outcomes remain recoverable.
  console.error(`Phone Use operation: ${operationId}`);
  const response = await (
    await client()
  ).create({
    body: {
      id: operationId,
      deviceId: options.connectionId,
      action: phoneActionSchema.parse(action),
    },
  });
  if (response.status !== 200)
    handleError(
      response,
      `Operation submission is uncertain; inspect ${operationId} before retrying`,
    );
  const operation = await waitForOperation(response.body, wait);
  await renderOperation(operation, options.output);
}
function pending(operation: Awaited<ReturnType<typeof readOperation>>) {
  return ["queued", "running", "approval_required"].includes(operation.status);
}

async function waitForOperation(
  initial: Awaited<ReturnType<typeof readOperation>>,
  seconds: number,
) {
  const deadline = Date.now() + seconds * 1000;
  const owner = new AbortController();
  const timer = setTimeout(() => {
    owner.abort();
  }, seconds * 1000);
  let operation = initial;
  let notifier: RealtimeNotifier | undefined;
  try {
    if (!pending(operation) || seconds === 0) return operation;
    if (!operation.realtime)
      operation = await readOperation(operation.id, true, owner.signal);
    if (operation.realtime)
      notifier = createRealtimeNotifier(operation.realtime, owner.signal);
    // Subscribe first, then read again: completion may race token setup.
    while (pending(operation) && Date.now() < deadline) {
      operation = await readOperation(operation.id, false, owner.signal);
      if (pending(operation))
        await waitForRealtimeChange(notifier, deadline, owner.signal);
    }
    return operation;
  } catch (error) {
    if (!owner.signal.aborted) throw error;
    return operation;
  } finally {
    clearTimeout(timer);
    owner.abort();
    await notifier?.close();
  }
}

export const phoneUseCommand = new Command("phone-use")
  .description("Internal iPhone automation through Okou iOS Use")
  .addHelpText(
    "after",
    `\nOpen Okou iOS Use, sign in and go online. Online means connected with control available.\nUse okou remote list --json to find the iOS connection ID and pass it as --connection-id to each action. Request device access if needed with okou remote request-access <connection-id> --reason "<purpose>" --callback-prompt "<next step>".\nStart a session, observe the foreground UI and open the app requested by the task. The companion can observe its own App, the Home screen and alerts. Observe before every tap, type or swipe. Use fresh snapshot and element IDs. Reobserve after changes. Keep screenshots private. Stop on lock, expiry, ownership change or missing authority. Preserve operation IDs. Never replay unknown effects. Secrets and device unlock require the owner.\nAuthorized input runs directly without local screen, label or gesture classification. Follow the task authorization and applicable confirmation rules. Use status or wait <operationId> to read existing receipts. An approval_required receipt comes from an older companion that needs updating. Stop at completion. A missing native acknowledgement does not rule out an in-flight effect.\n`,
  );
phoneUseCommand
  .command("devices")
  .description("List your registered phones")
  .action(
    withErrorHandler(async () => {
      const result = await (await client()).devices();
      if (result.status !== 200) handleError(result, "Could not list phones");
      console.log(JSON.stringify(result.body, null, 2));
    }),
  );
phoneUseCommand
  .command("status <operationId>")
  .option("--output <dir>", "Save a private screenshot")
  .action(
    withErrorHandler(async (id: string, options: { output?: string }) => {
      await inspect(id, options.output);
    }),
  );
phoneUseCommand
  .command("wait <operationId>")
  .description(
    "Read an existing operation until completion; never resubmit input",
  )
  .option("--timeout <seconds>", "Wait at most 300 seconds", "300")
  .option("--output <dir>", "Save a private screenshot")
  .action(
    withErrorHandler(
      async (id: string, options: { timeout: string; output?: string }) => {
        const seconds = Number(options.timeout);
        if (!Number.isFinite(seconds) || seconds < 0 || seconds > 300)
          throw new Error("--timeout must be between 0 and 300 seconds");
        const initial = await readOperation(id, true);
        await renderOperation(
          await waitForOperation(initial, seconds),
          options.output,
        );
      },
    ),
  );
function actionCommand(name: string, description: string) {
  return phoneUseCommand
    .command(name)
    .option(
      "--connection-id <id>",
      "iOS connection ID from okou remote list --json",
      (value: string) => {
        if (!connectionIdSchema.safeParse(value).success) {
          throw new InvalidArgumentError(
            "Expected a UUID for the iOS connection",
          );
        }
        return value;
      },
    )
    .description(description)
    .option(
      "--id <uuid>",
      "Stable operation identity; reuse only for the identical request",
    )
    .option("--wait <seconds>", "Wait up to 45 seconds", "30")
    .option("--output <dir>", "Save a private screenshot");
}
actionCommand("start", "Begin an exclusive native task session")
  .requiredOption("--goal <goal>", "Concrete task goal")
  .action(
    withErrorHandler(
      async (options: PhoneOperationOptions & { goal: string }) => {
        return execute({ kind: "session.start", goal: options.goal }, options);
      },
    ),
  );
actionCommand("observe", "Observe the foreground app").action(
  withErrorHandler(async (options: PhoneOperationOptions) => {
    return execute({ kind: "observe" }, options);
  }),
);
actionCommand("open <bundleId>", "Open an app").action(
  withErrorHandler(async (app: string, options: PhoneOperationOptions) => {
    return execute({ kind: "app.open", app }, options);
  }),
);
actionCommand("tap", "Tap an element from a current snapshot")
  .requiredOption("--app <bundleId>", "Expected app")
  .requiredOption("--snapshot <uuid>", "Snapshot ID")
  .requiredOption("--element <id>", "Element ID")
  .action(
    withErrorHandler(
      async (
        options: PhoneOperationOptions & {
          app: string;
          snapshot: string;
          element: string;
        },
      ) => {
        return execute(
          {
            kind: "tap",
            app: options.app,
            snapshotId: options.snapshot,
            elementId: options.element,
          },
          options,
        );
      },
    ),
  );
actionCommand("type", "Type into the current ordinary text field")
  .requiredOption("--app <bundleId>", "Expected app")
  .requiredOption("--snapshot <uuid>", "Snapshot ID")
  .requiredOption("--text <text>", "Text without control characters")
  .action(
    withErrorHandler(
      async (
        options: PhoneOperationOptions & {
          app: string;
          snapshot: string;
          text: string;
        },
      ) => {
        return execute(
          {
            kind: "type",
            app: options.app,
            snapshotId: options.snapshot,
            text: options.text,
          },
          options,
        );
      },
    ),
  );
actionCommand("swipe", "Scroll the current app")
  .requiredOption("--app <bundleId>", "Expected app")
  .requiredOption("--snapshot <uuid>", "Snapshot ID")
  .requiredOption("--direction <direction>", "up, down, left or right")
  .action(
    withErrorHandler(
      async (
        options: PhoneOperationOptions & {
          app: string;
          snapshot: string;
          direction: PhoneAction["direction"];
        },
      ) => {
        return execute(
          {
            kind: "swipe",
            app: options.app,
            snapshotId: options.snapshot,
            direction: options.direction,
          },
          options,
        );
      },
    ),
  );
actionCommand(
  "stop",
  "Close this Run's phone admission; in-flight authorized input may finish",
).action(
  withErrorHandler(async (options: PhoneOperationOptions) => {
    return execute({ kind: "session.stop" }, options);
  }),
);
