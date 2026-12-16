import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { parseEnv } from "node:util";

const file = new URL("../turbo/apps/api/.env.local", import.meta.url);
let contents = readFileSync(file, "utf8");
const base = parseEnv(contents);
const overrides = parseEnv(readFileSync(0, "utf8"));
const allowed = new Set([
  "CLERK_WEBHOOK_SIGNING_SECRET",
  "OKOU_BROWSER_USE_EXTENSION_ID",
  "R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID",
  "R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY",
]);
const env = { ...base, ...overrides };
if (
  Boolean(env.R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID) !==
  Boolean(env.R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY)
) {
  throw new Error("Set both private R2 credentials in apps/api/.env.dev.local");
}
if (!env.OKOU_BROWSER_USE_EXTENSION_ID && env.OKOU_BROWSER_USE_API_KEY) {
  const resolver = new URL(
    "../.github/scripts/release/resolve-browser-extension.mjs",
    import.meta.url,
  );
  overrides.OKOU_BROWSER_USE_EXTENSION_ID = execFileSync(
    process.execPath,
    [fileURLToPath(resolver)],
    {
      encoding: "utf8",
      env: { OKOU_BROWSER_USE_API_KEY: env.OKOU_BROWSER_USE_API_KEY },
    },
  ).trim();
}
for (const [name, value] of Object.entries(overrides)) {
  if (
    !allowed.has(name) ||
    !(name in base) ||
    !/^[A-Za-z0-9_+/=-]+$/.test(value)
  ) {
    throw new Error("Invalid field or value in apps/api/.env.dev.local");
  }
  contents = contents.replace(
    new RegExp(`^${name}=.*$`, "m"),
    `${name}=${value}`,
  );
}
writeFileSync(file, contents);
