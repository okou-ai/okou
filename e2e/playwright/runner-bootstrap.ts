import { readFile } from "node:fs/promises";
import { join } from "node:path";

import { RunnerApiError } from "./lib/api-response";
import {
  bootstrapFailureMessage,
  bootstrapRunnerAccounts,
  parseRunnerBootstrapCredential,
  RUNNER_BOOTSTRAP_ROLES,
  type RunnerBootstrapRole,
  type RunnerBootstrapTarget,
} from "./lib/runner-bootstrap";

async function readRoleCredential(
  credentialsDirectory: string,
  role: RunnerBootstrapRole,
) {
  const filePath = join(
    credentialsDirectory,
    `e2e-api-credentials-${role}.json`,
  );
  let text: string;
  try {
    text = await readFile(filePath, "utf8");
  } catch {
    throw new RunnerApiError(`${role}: failed to read credentials file`);
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new RunnerApiError(`${role}: credentials file is not valid JSON`);
  }
  return parseRunnerBootstrapCredential(parsed, role);
}

async function main(): Promise<void> {
  const credentialsDirectory = process.argv[2];
  if (!credentialsDirectory) {
    throw new RunnerApiError(
      "Usage: runner-bootstrap.ts <credentials-directory>",
    );
  }
  const targets: RunnerBootstrapTarget[] = [];
  for (const config of RUNNER_BOOTSTRAP_ROLES) {
    const credential = await readRoleCredential(
      credentialsDirectory,
      config.role,
    );
    targets.push({ ...config, credential });
  }
  await bootstrapRunnerAccounts(targets, {
    vercelAutomationBypassSecret: process.env.VERCEL_AUTOMATION_BYPASS_SECRET,
    onRoleStart: (role) => console.log("Starting runner E2E bootstrap", role),
    onRoleFinish: (role) => console.log("Finished runner E2E bootstrap", role),
  });
}

void main().catch((error: unknown) => {
  console.error(bootstrapFailureMessage(error));
  process.exitCode = 1;
});
