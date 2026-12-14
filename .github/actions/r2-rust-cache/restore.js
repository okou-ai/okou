"use strict";

const { createLogger, getBooleanInput, getInput, setOutput } = require("./lib/actions");
const { runRestore } = require("./lib/cache");

async function main() {
  const logger = createLogger();
  try {
    await runRestore({
      workspaces: getInput("workspaces") || ".",
      sharedKey: getInput("shared-key"),
      lookupOnly: getBooleanInput("lookup-only", false),
      r2AccessKeyId: getInput("r2-access-key-id"),
      r2SecretAccessKey: getInput("r2-secret-access-key"),
      r2AccountId: getInput("r2-account-id"),
      r2BucketName: getInput("r2-bucket-name"),
      logger,
    });
  } catch (err) {
    logger.warning(`Unexpected restore error: ${err && err.message ? err.message : String(err)}`);
    setOutput("cache-hit", "false");
  }
}

main();
