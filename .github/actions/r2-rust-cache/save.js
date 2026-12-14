"use strict";

const { createLogger, getBooleanInput, getInput } = require("./lib/actions");
const { runSave } = require("./lib/cache");

async function main() {
  const logger = createLogger();
  try {
    await runSave({
      saveIf: getBooleanInput("save-if", false),
      r2AccessKeyId: getInput("r2-access-key-id"),
      r2SecretAccessKey: getInput("r2-secret-access-key"),
      r2AccountId: getInput("r2-account-id"),
      r2BucketName: getInput("r2-bucket-name"),
      logger,
    });
  } catch (err) {
    logger.warning(`Unexpected save error: ${err && err.message ? err.message : String(err)}`);
  }
}

main();
