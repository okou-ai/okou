// Used by the API deployment and cleanup jobs under their shared job-ref lock.
// Derive every public host from the validated ref. Never inherit production
// routes, secrets or storage from the top level of the Wrangler configuration.
const fs = require("node:fs");
const path = require("node:path");
const os = require("node:os");
const { randomUUID } = require("node:crypto");

function hostPreview(ref) {
  // A 48-hex private capability needs 51 of the DNS label's 63 bytes.
  if (!/^(?:pr-[1-9][0-9]{0,6}|staging)$/u.test(ref)) {
    throw new Error("Invalid Host Worker preview reference");
  }
  const suffix = `--${ref}.sites.vm7.io`;
  return {
    name: `okou-host-preview-${ref}`,
    pattern: `*${suffix}/*`,
    fileHost: `files${suffix}`,
  };
}

function hostConfig(ref, runtime, raw, account, apiOrigin) {
  const preview = hostPreview(ref);
  const test = raw.env.test;
  const buckets = {
    HOSTED_SITES_BUCKET: runtime.R2_HOSTED_SITES_BUCKET_NAME,
    PUBLIC_ARTIFACTS_BUCKET: runtime.R2_USER_ARTIFACTS_BUCKET_NAME,
    PRIVATE_ARTIFACTS_BUCKET: runtime.R2_PRIVATE_ARTIFACTS_BUCKET_NAME,
  };
  if (
    runtime.ENV !== "preview" ||
    runtime.OKOU_PREVIEW_JOB_REF !== ref ||
    runtime.OKOU_API_BACKEND_URL !== apiOrigin ||
    runtime.APP_URL !== `https://${ref}-app.omby.ai` ||
    runtime.OKOU_PUBLIC_HOST_DOMAIN !== "sites.vm7.io" ||
    runtime.OKOU_HOST_SCHEME !== "https" ||
    runtime.PUBLIC_ARTIFACT_SHARES_BASE_URL !== `https://${preview.fileHost}` ||
    runtime.R2_ACCOUNT_ID !== account ||
    test.r2_buckets.length !== Object.keys(buckets).length ||
    !Object.entries(buckets).every(([name, bucket]) =>
      test.r2_buckets.some(
        (item) =>
          item.binding === name &&
          item.bucket_name === bucket &&
          bucket.endsWith("-dev"),
      ),
    )
  ) {
    throw new Error(
      "Host Worker preview must match its API and development storage",
    );
  }
  return {
    name: preview.name,
    account_id: account,
    main: raw.main,
    compatibility_date: raw.compatibility_date,
    compatibility_flags: raw.compatibility_flags,
    images: test.images,
    workers_dev: false,
    preview_urls: false,
    routes: [{ pattern: preview.pattern, zone_name: "vm7.io" }],
    r2_buckets: test.r2_buckets,
    vars: {
      HOST_DOMAIN: runtime.OKOU_PUBLIC_HOST_DOMAIN,
      OKOU_HOST_DOMAIN: runtime.OKOU_PUBLIC_HOST_DOMAIN,
      OKOU_PREVIEW_JOB_REF: ref,
      PUBLIC_ARTIFACT_HOST: preview.fileHost,
      HOSTED_SITE_API_ORIGIN: apiOrigin,
      ARTIFACT_OG_API_ORIGIN: apiOrigin,
      HOSTED_SITE_AUTH_URL: `${runtime.APP_URL}/hosted-site-authorize`,
    },
  };
}

function deployHost(config, secret, root, command) {
  if (!secret?.trim()) throw new Error("Missing preview API credential");
  const secretFile = path.join(
    os.tmpdir(),
    `host-preview-${randomUUID()}.json`,
  );
  const file = path.join(
    root,
    "turbo/apps/host-worker",
    `.preview-${randomUUID()}.json`,
  );
  fs.writeFileSync(file, JSON.stringify(config), { flag: "wx", mode: 0o600 });
  try {
    fs.writeFileSync(
      secretFile,
      JSON.stringify({ VERCEL_AUTOMATION_BYPASS_SECRET: secret }),
      { flag: "wx", mode: 0o600 },
    );
    command(
      `Deploy ${config.name} on ${config.routes[0].pattern}`,
      [
        "--dir",
        "turbo/apps/host-worker",
        "exec",
        "wrangler",
        "deploy",
        "--config",
        file,
        "--secrets-file",
        secretFile,
      ],
      { WRANGLER_SEND_METRICS: "false", CI: "true" },
      root,
    );
  } finally {
    fs.rmSync(secretFile, { force: true });
    fs.rmSync(file, { force: true });
  }
}

module.exports = { hostPreview, hostConfig, deployHost };
