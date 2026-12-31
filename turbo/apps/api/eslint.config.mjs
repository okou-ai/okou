import { zodConfig } from "@okouai/eslint-rules/zod";
import fs from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { config, oxlint } from "@okouai/eslint-config/base";
import { apiLintPlugin, transactionSqlParser } from "@okouai/eslint-rules/api";
import ccstatePlugin from "@okouai/eslint-rules/ccstate";

const packageRoot = dirname(fileURLToPath(import.meta.url));
const waitUntilBaseline = JSON.parse(
  fs.readFileSync(
    resolve(packageRoot, "../../wait-until-baseline.json"),
    "utf8",
  ),
);

// The gateway type-check project (tsconfig.gateways.json) is the single source
// of truth for which modules are allowed to resolve the isolated SDKs, so read
// its file list rather than restating it here. Globs would silently under-
// enforce the boundary, so reject them.
const gatewayModules = JSON.parse(
  fs.readFileSync(resolve(packageRoot, "tsconfig.gateways.json"), "utf8"),
).include.map((entry) => {
  if (entry.includes("*")) {
    throw new Error(
      `tsconfig.gateways.json must list files, not globs: ${entry}`,
    );
  }
  return resolve(packageRoot, entry);
});

// Third-party declaration surfaces that only the gateway project may resolve.
// Add a scope here once its clients move into tsconfig.gateways.json; see
// the ablation numbers in PR #25714.
const isolatedDependencies = [
  "@aws-sdk",
  "@clerk",
  "@slack",
  "@smithy",
  "@stripe/link-sdk",
  "stripe",
];

const gatewayBoundaryOptions = {
  modules: gatewayModules,
  isolatedDependencies,
};

// Module state that may outlive one request; see
// docs/api/api-ccstate.md#no-cross-request-state. Entries are clients, fixed
// configuration, immutable code-derived values and test controls. Never add
// request, user or provider data here: store that in the database.
const crossRequestStateOwners = {
  "src/lib/audit-context.ts": ["context"],
  "src/lib/connector-oauth-settings.ts": ["connectorOAuthSettings"],
  "src/lib/db-instrumentation.ts": [
    "scopedRuntimePoolQuerySpan",
    "scopedPgPoolAcquisitionCapture",
    "scopedPgQueryExecutionCapture",
  ],
  "src/lib/db.ts": ["pool", "nodeDb"],
  "src/lib/email-markdown.ts": ["markdown"],
  "src/lib/env-schema.ts": ["apiEnvSchema"],
  "src/lib/env.ts": ["environmentScope"],
  "src/lib/log.ts": ["loggerRegistry", "debugPatterns", "getAxiomLogger"],
  "src/lib/request-runtime.ts": ["requestRuntime"],
  "src/lib/s3-client.ts": ["nodeS3Transport", "nodeClient"],
  "src/lib/secret-kms-client.ts": ["secretKmsClient", "testSecretKmsClient"],
  "src/lib/time.ts": ["getMockedNow", "scopedMockNow", "getMockedMonotonicNow"],
  "src/signals/auth/tokens.ts": ["getJwtKey"],
  "src/signals/autonomy-budget-limit.ts": ["maxAutonomyBudget"],
  "src/signals/context/request-io.ts": ["invocation"],
  "src/signals/external/axiom.ts": ["axiomIngestClients"],
  "src/signals/external/clerk.ts": ["clerkSdk", "clerkClient"],
  "src/signals/external/gcp-fcm-auth.ts": [
    "fixedBaseConfiguration",
    "fixedFcmServiceAccount",
    "fixedCertificateChain",
  ],
  "src/signals/external/hosted-domain-setup.ts": ["cloudflareHostnames"],
  "src/signals/external/mcp-server.ts": [
    "schemaDescriptions",
    "listProjectThreadsSchemas",
    "createChatThreadSchemas",
    "prepareVoiceUploadSchemas",
    "completeVoiceUploadSchemas",
    "getVoicePlaybackUrlSchemas",
  ],
  "src/signals/external/s3.ts": ["contentBundleSigning"],
  "src/signals/external/sandbox-op-log.ts": ["telemetryAxiomClient"],
  "src/signals/external/stripe-client.ts": [
    "getMockedListInvoices",
    "getMockedStripeClient",
  ],
  // Reports how warm the instance itself is; no request reads its value.
  "src/signals/services/api-dispatch-timing.service.ts": [
    "apiProcessDispatchState",
  ],
  "src/signals/services/connector-catalog-compatibility.service.ts": [
    "connectorCatalogExecutableCapabilityState",
  ],
  "src/signals/services/connector-catalog-runtime.service.ts": [
    "providerRegistrations",
  ],
  "src/signals/services/connector-runner-firewall-catalog.service.ts": [
    "localModelProviderFirewalls",
  ],
  "src/signals/services/iroh-transport.ts": ["getRelayTokenSigningKey"],
  "src/signals/services/node-ticket.ts": ["getNodeTicketKey"],
  "src/signals/services/subscription-usage-storage.ts": [
    "getCodexMemberDigestKey",
  ],
  "src/signals/utils.ts": ["tracker"],
};

const restrictedSyntax = [
  {
    selector: "MemberExpression[object.name='process'][property.name='env']",
    message:
      "Use env(name) from lib/env (or signals/external/env) instead of process.env. process.env is only allowed in lib/env.ts.",
  },
  {
    selector:
      "CallExpression[callee.object.name='vi'][callee.property.name='stubEnv']",
    message:
      "Use mockEnv(name, value) from lib/env instead of vi.stubEnv. vi.stubEnv is only allowed in __tests__/env-stub.ts for module-load-time bootstrap.",
  },
  {
    selector:
      "CallExpression[callee.object.name='Date'][callee.property.name='now']",
    message:
      "Use now() from lib/time instead of Date.now() so tests can mock time.",
  },
  {
    selector: "NewExpression[callee.name='Date'][arguments.length=0]",
    message:
      "Use nowDate() from lib/time instead of new Date() so tests can mock time.",
  },
  {
    selector: "CallExpression[callee.name='setTimeout']",
    message:
      "Use delay() from the signal-timers package instead of setTimeout, and pass the correct AbortSignal.",
  },
  {
    selector: "CallExpression[callee.name='setInterval']",
    message:
      "Use delay() from the signal-timers package instead of setInterval, and pass the correct AbortSignal.",
  },
  {
    selector: "CallExpression[callee.property.name='setTimeout']",
    message:
      "Use delay() from the signal-timers package instead of setTimeout, and pass the correct AbortSignal.",
  },
  {
    selector: "CallExpression[callee.property.name='setInterval']",
    message:
      "Use delay() from the signal-timers package instead of setInterval, and pass the correct AbortSignal.",
  },
  {
    selector: "TryStatement",
    message:
      "try/catch is not allowed. Centralize guarded operations in signals/utils.ts (e.g. safeJsonParse).",
  },
];

// Promise chaining ban — see issue #13535. .then/.catch hide error and
// loading state; production code should await and centralize guarded async
// work in signals/utils.ts (settle, safeJsonParse, detach, etc.).
const promiseChainSyntax = [
  {
    selector: "CallExpression[callee.property.name='then']",
    message:
      "Promise.then is not allowed. Use await, or centralize the guarded async in signals/utils.ts (settle, detach).",
  },
  {
    selector: "CallExpression[callee.property.name='catch']",
    message:
      "Promise.catch is not allowed. Use settle from signals/utils.ts (or detach for fire-and-forget).",
  },
];

// Narrow exception policy for the promise-chain ban (issue #13535):
// only infrastructure that wraps runtime primitives stays on raw
// .then/.catch. Production code under src/signals/routes and
// src/signals/services must route through the centralized helpers
// (settle, tapError, onRejection, detach, bestEffort).
const promiseChainAllowlist = [
  // pg/OTel instrumentation: needs .then chains around the wrapped pg.query
  // call to attach span lifecycle without forcing an async wrapper around
  // every callback-style overload.
  "src/lib/db-instrumentation.ts",
  // Logger flush: detached `?.catch(() => {})` on Sentry flush in process exit
  // path; cannot use signals/utils helpers because lib/ must not import them.
  "src/lib/log.ts",
  // Centralized async helpers — these implement .then/.catch so the rest of
  // the codebase doesn't have to.
  "src/signals/utils.ts",
];

// Test-boundary exception lists name exact files (#37440). A missing path is a
// stale entry, so loading this config fails instead of letting dead
// exemptions accumulate. Globs would silently admit new files; reject them.
function exactTestPaths(label, files) {
  for (const file of files) {
    if (/[*?{}[\]]/.test(file)) {
      throw new Error(`${label} must list exact files, not globs: ${file}`);
    }
    if (!fs.existsSync(resolve(packageRoot, file))) {
      throw new Error(
        `${label} lists a missing file: ${file}. Remove the stale entry; see docs/api/api-testing.md#test-lint-exceptions.`,
      );
    }
  }
  return files;
}

// API tests, suites, cases, benchmarks, fixtures, their helpers and
// executable acceptance entrypoints; mirrors isTestModule in
// @okouai/eslint-rules. They construct and observe cases only through production
// interfaces; see docs/api/api-testing.md#no-private-state-access.
const apiTestModuleFiles = [
  "src/**/__tests__/**/*.ts",
  "src/**/__benches__/**/*.ts",
  "src/**/*.bench.ts",
  "src/**/*.test.ts",
  "src/**/*.spec.ts",
  "src/**/*.suite.ts",
  "src/**/*.cases.ts",
  "src/**/test-fixtures/**/*.ts",
  "scripts/**/acceptance.ts",
  "scripts/**/fixture.ts",
];

// Exact infrastructure files that own a specific private dependency. Each
// entry states its responsibility; none may construct or observe business
// state. Never add a scenario fixture here.
const apiTestInfrastructure = [
  {
    file: "src/__tests__/global-setup.ts",
    kinds: ["db-driver"],
    reason:
      "Applies the fixed SQL seed files once per run with one short-lived pg client and checks the UTC session.",
  },
  {
    file: "src/__tests__/pglite-setup.ts",
    kinds: ["db-handle"],
    reason:
      "Binds the centralized DB transport to the current case's database; production SQL is unchanged.",
  },
  {
    file: "src/__tests__/test-context.ts",
    kinds: ["db-handle"],
    reason: "Final case disposal closes the connection pool.",
  },
  {
    file: "src/test-fixtures/pglite-database.ts",
    kinds: ["db-driver"],
    reason:
      "Sole PGlite engine owner (api/no-test-database-binding); builds the isolated case engine.",
  },
  {
    file: "src/test-fixtures/connector-catalog.ts",
    kinds: ["service"],
    reason:
      "Reads the connector catalog source configuration only to restore the external S3 mock.",
  },
].map((entry) => {
  exactTestPaths("apiTestInfrastructure", [entry.file]);
  return entry;
});

// Production `*ForTest(s)` exports that tests may use. Each is a boundary
// control, not a way to construct business state; see
// docs/api/api-testing.md#boundary-test-controls.
const boundaryTestControls = [
  {
    file: "src/lib/secret-kms-client.ts",
    exports: ["setSecretKmsClientForTests"],
    reason: "Installs the external KMS client mock.",
  },
  {
    file: "src/lib/time.ts",
    exports: ["withMockNowForTest", "withNowScopeForTest"],
    reason: "Scoped application clock control owned by one case.",
  },
  {
    file: "src/signals/utils.ts",
    exports: ["collectAllDetachedErrorsForTest"],
    reason: "Detached-error ownership hooks for case teardown.",
  },
  {
    file: "src/signals/autonomy-budget-limit.ts",
    exports: ["updateMaxAutonomyBudgetForTest$"],
    reason:
      "Ethan-approved exception (#37440): lets tests drive the real delegation chain with a tiny limit instead of 128 hops; production stays at 128.",
  },
].map((entry) => {
  exactTestPaths("boundaryTestControls", [entry.file]);
  return entry;
});

const apiTestLoggerImportMessage =
  "API tests must not observe the logger. Assert HTTP responses and effects instead; see docs/api/api-testing.md#no-diagnostics-observation.";

const apiTestDiagnosticsMessage =
  "API tests must not observe the logger or telemetry; assert HTTP responses and effects. See docs/api/api-testing.md#no-diagnostics-observation.";

const apiServiceDirectoryTestMessage =
  "API service-directory tests are prohibited. Exercise behavior through production entry points under routes/__tests__. See docs/api/api-testing.md#file-location.";

const apiTestDiagnosticsSyntax = [
  {
    selector: 'MemberExpression[property.name="axiomLogging"]',
    message: apiTestDiagnosticsMessage,
  },
  {
    selector: 'MemberExpression[property.name="sdkIngest"]',
    message: apiTestDiagnosticsMessage,
  },
  {
    selector: 'MemberExpression[property.name="useRealTelemetry"]',
    message: apiTestDiagnosticsMessage,
  },
];

const lowerLayerRouteImportMessage =
  "Lower layers must not import HTTP route or bootstrap aggregation modules. Move shared behavior to lib, command, computed, external, or service modules.";

const apiTestLoggerImportPatterns = ["**/lib/log", "**/lib/log.js"];

export default [
  {
    ignores: [".typecheck/**"],
  },
  ...config,
  zodConfig,
  {
    files: [
      "src/signals/services/pick-chat-run.service.ts",
      "src/signals/services/thread-claim-run.service.ts",
    ],
    plugins: { api: apiLintPlugin },
    rules: {
      // These two factories declare one owned graph. Keep the 128-line limit
      // on every operational callback and ordinary function, while checking
      // that the exempted owner itself contains only graph declarations.
      "api/max-signal-owner-lines": [
        "error",
        {
          max: 128,
          owners: ["createPickObjects", "createThreadClaimRunObjects"],
        },
      ],
    },
  },
  {
    files: ["src/**/*.ts"],
    plugins: {
      api: apiLintPlugin,
      ccstate: ccstatePlugin,
    },
    rules: {
      "api/no-catch-abort": "error",
      "api/no-fn-dollar-suffix": "error",
      "api/no-getter-setter-params": "error",
      "api/no-logger-info": "error",
      "api/no-new-promise": "error",
      "api/no-sql-raw": "error",
      "api/no-store-in-params": "error",
      "api/no-unsafe-sql-interpolation": "error",
      "api/prefer-drizzle-apis": "error",
      "api/require-execute-row-schema": "error",
      "api/require-sql-result-mapping": "error",
      "api/signal-check-await": "error",
      "ccstate/no-accessor-escape": "error",
      "ccstate/no-command-in-command": "error",
      "api/no-new-advisory-lock": "error",
    },
  },
  {
    files: ["src/**/*.ts"],
    ignores: [
      ...apiTestModuleFiles,
      ...exactTestPaths(
        "crossRequestStateOwners",
        Object.keys(crossRequestStateOwners),
      ),
    ],
    rules: { "api/no-cross-request-state": "error" },
  },
  ...Object.entries(crossRequestStateOwners).map(([file, allowed]) => {
    return {
      files: [file],
      rules: { "api/no-cross-request-state": ["error", { allowed }] },
    };
  }),
  {
    files: ["scripts/**/*.ts"],
    plugins: { api: apiLintPlugin },
    rules: { "api/no-new-advisory-lock": "error" },
  },
  {
    files: ["**/*.{ts,tsx,mts,cts,js,jsx,mjs,cjs}"],
    plugins: { api: apiLintPlugin },
    linterOptions: { reportUnusedDisableDirectives: "error" },
    rules: {
      "api/isolate-pg-setup-app-only": "error",
      "api/no-db-transaction": "error",
      "api/no-wait-until": [
        "error",
        { root: packageRoot, sites: waitUntilBaseline.sites },
      ],
      "api/db-transaction-exemptions": "error",
    },
  },
  {
    files: ["**/*.sql"],
    languageOptions: { parser: transactionSqlParser },
    plugins: { api: apiLintPlugin },
    linterOptions: { reportUnusedDisableDirectives: "error" },
    rules: {
      "api/no-db-transaction": "error",
      "api/db-transaction-exemptions": "error",
    },
  },
  {
    files: ["**/*.{ts,tsx,mts,cts,js,jsx,mjs,cjs,sql}"],
    ignores: ["src/scripts/dev-bench-seed.ts"],
    rules: {
      "api/no-direct-chat-thread-write": "error",
      "api/no-direct-artifact-write": "error",
      "api/no-direct-remote-device-write": "error",
    },
  },
  {
    files: ["src/**/*.{ts,sql}"],
    // Dedicated custom account writers never address a built-in row.
    ignores: [
      "src/signals/services/custom-connector-credential-storage.service.ts",
      "src/signals/routes/feishu-oauth-publication.ts",
      "src/signals/services/custom-connector-oauth2.service.ts",
      "src/signals/services/custom-connector-automatic-oauth.service.ts",
      "src/signals/services/custom-connector-oauth-write.service.ts",
      "src/signals/services/feishu-disconnect-plan.ts",
      "src/signals/services/feishu-disconnect-publication.ts",
    ],
    rules: { "api/no-direct-connector-write": "error" },
  },
  {
    files: ["src/**/*.ts", "scripts/**/*.ts"],
    ignores: [
      "**/__tests__/**",
      "**/test-fixtures/**",
      "**/*.test.ts",
      "**/*.spec.ts",
    ],
    rules: { "api/no-database-trigger": "error" },
  },
  {
    files: ["src/**/*.ts"],
    ignores: [
      "src/**/__tests__/**",
      "src/**/__benches__/**",
      "src/**/test/**",
      "src/**/tests/**",
      "src/**/mocks/**",
      "src/**/test-fixtures/**",
      "src/**/*.test.ts",
      "src/**/*.spec.ts",
      "src/**/*.bench.ts",
      "src/**/test-context.ts",
      "src/scripts/**",
    ],
    rules: {
      "ccstate/no-create-store": "error",
    },
  },
  // Only the invocation entry points may construct a Store. Their other
  // helpers and all forwarding of the factory remain subject to the ban.
  ...[
    ["src/signals/context/route.ts", "honoSignalHandler"],
    ["src/worker.ts", "tail"],
  ].map(([file, entryPoint]) => {
    return {
      files: [file],
      rules: {
        "ccstate/no-create-store": ["error", { entryPoint }],
      },
    };
  }),
  {
    files: ["src/lib/connector-oauth-state.ts"],
    rules: {
      // #60266 requires production counts for staged bytes, logical exchanges
      // and completion outcomes. Axiom drops debug and HTTP 200 also covers
      // cancellations. Only the bounded, typed lifecycle event goes to info.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["Connector OAuth lifecycle"] },
      ],
    },
  },
  {
    files: ["src/signals/services/telegram-data.service.ts"],
    rules: {
      // #39897 needs both failed and successful readiness probes to explain
      // different attempts. Axiom drops debug; info preserves one content-free
      // receipt per unlinked check without warning on every transient failure.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["Telegram connection readiness checked"] },
      ],
    },
  },
  {
    files: ["src/signals/services/codex-reset-credit-expiry.service.ts"],
    rules: {
      // One record per provider read, which the stored expiry limits to one per
      // account every five minutes. Axiom drops debug events, so keep it at info.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["codex reset credit expiry read"] },
      ],
    },
  },
  {
    files: [
      "src/signals/services/model-provider-subscription-usage.service.ts",
    ],
    rules: {
      // A 503 from the ChatGPT usage endpoint is a bounded, already recovered
      // outcome — the list response still carries the stored provider row — so
      // `warn` put every occurrence into the production error review. A
      // sustained rate is still the real signal and the record carries the
      // `status` and provider identity a genuine ChatGPT outage needs, so it
      // has to survive Axiom's info default; debug would drop it entirely.
      // Every other refresh failure, including authentication rejections,
      // stays on the shared warn path.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["codex usage unavailable upstream"] },
      ],
    },
  },
  {
    files: ["src/signals/services/onboarding.service.ts"],
    rules: {
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: ["Morning Brief onboarding provisioning outcome"],
        },
      ],
    },
  },
  {
    files: ["src/signals/services/morning-brief-enrollment-worker.service.ts"],
    rules: {
      // Only a first attempt, a changed error, or an actual install reaches
      // this record, so it is bounded by enrollment progress rather than by
      // cron ticks. Axiom's default transport drops debug events, and the
      // skipped reasons are the only evidence that enrollment ran and chose
      // not to install.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["Morning Brief enrollment changed"] },
      ],
    },
  },
  {
    files: ["src/signals/routes/webhooks-clerk.ts"],
    rules: {
      // One record per organization-membership creation. Failures already
      // reach Axiom at warn; the succeeded and skipped outcomes must survive
      // the info default too, or a silent dataset is indistinguishable from a
      // working one.
      "api/no-logger-info": [
        "error",
        { allowedMessages: ["Morning Brief membership provisioning outcome"] },
      ],
    },
  },
  {
    files: ["src/signals/routes/user-preferences.ts"],
    rules: {
      // Both records fire on the timezone initialize call, which an
      // authenticated session invokes once. They share their details object
      // with the warn branch beside them, so retaining them at info adds no
      // field that Axiom does not already receive on failure.
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: [
            "Morning Brief timezone provisioning outcome",
            "Morning Brief initialization outcome",
          ],
        },
      ],
    },
  },
  {
    files: ["src/signals/routes/webhooks-built-in-generations.ts"],
    rules: {
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: [
            "Fal built-in generation webhook reported failed generation",
          ],
        },
      ],
    },
  },
  {
    files: ["src/signals/services/agent-webhook-events.service.ts"],
    rules: {
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: [
            "Required database run output projection backpressured",
          ],
        },
      ],
    },
  },
  {
    files: ["src/signals/services/agent-run-failure-log.service.ts"],
    rules: {
      // Guest root filesystem exhaustion is already a classified, bounded
      // execution condition. Preserve the canonical INFO behavior without
      // allowing unrelated completion messages to bypass the noise gate.
      "api/no-logger-info": ["error", { allowedMessages: ["Run failed"] }],
    },
  },
  {
    files: ["src/signals/services/cron-snapshot-chat-events.service.ts"],
    rules: {
      // An expected per-head deadline is bounded backpressure, not a warning,
      // but a genuinely stuck head still needs its stage and duration. Axiom's
      // default transport drops debug events, so retain this record at info.
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: ["Timed out Chat Event Snapshot candidate"],
        },
      ],
    },
  },
  {
    files: ["src/signals/routes/desktop-updates.ts"],
    rules: {
      // An exhausted manifest read is a bounded, recovered outcome that needs
      // no intervention, so `warn` only put every single one into the
      // production error review. A sustained rate is still the real signal and
      // the record carries the `failure_class`, `attempts` and
      // `provider_status` a genuine GitHub outage needs, so it has to survive
      // Axiom's info default; debug would drop it and the request log's `503`
      // is retained for too few days to stand in for it.
      "api/no-logger-info": [
        "error",
        {
          allowedMessages: ["Desktop update manifest upstream unavailable"],
        },
      ],
    },
  },
  {
    files: ["src/**/*.ts"],
    ignores: [
      "src/**/__tests__/**",
      "src/**/test/**",
      "src/**/tests/**",
      "src/**/mocks/**",
      "src/**/test-fixtures/**",
      "src/**/*.test.ts",
      "src/**/*.spec.ts",
      "src/**/test-context.ts",
    ],
    rules: {
      "okou/no-abort-signal-in-object-params": [
        "error",
        {
          allowedFunctions: [
            "createApp",
            "createAppWithRoutes",
            // Workers passes its disconnect signal on the platform Request.
            "workerFetch",
            "readTextLines",
            "createDir",
            "remove",
            "createTempFile",
            "exec",
          ],
        },
      ],
    },
  },
  {
    files: ["src/signals/utils.ts"],
    rules: {
      "api/no-new-promise": "off",
    },
  },
  {
    files: ["src/**/*.ts"],
    rules: {
      "api/no-package-variable": "error",
    },
  },
  {
    files: ["src/**/*.ts", "vitest.config.ts", "vitest.cli-parity.config.ts"],
    plugins: { api: apiLintPlugin },
    rules: {
      "api/no-test-database-binding": "error",
    },
  },
  // Gateway boundary. Tests are exempt: they type-check in their own smaller
  // program, so an SDK import there does not land in the core program.
  {
    files: ["src/**/*.ts"],
    ignores: ["src/**/__tests__/**/*.ts", "src/**/*.test.ts"],
    rules: {
      "api/gateway-typecheck-boundary": ["error", gatewayBoundaryOptions],
    },
  },
  {
    files: ["src/**/*.ts"],
    ignores: [
      "src/lib/env.ts",
      "src/lib/time.ts",
      ...exactTestPaths("restricted-syntax bootstrap exemptions", [
        "src/__tests__/env-stub.ts",
        "src/__tests__/global-setup-env.ts",
      ]),
    ],
    rules: {
      "no-restricted-syntax": [
        "error",
        ...restrictedSyntax,
        ...promiseChainSyntax,
      ],
    },
  },
  // Restore the rule without the promise-chain selectors for allowlisted
  // files and test files. Tests intentionally drive promise edge cases;
  // allowlisted production files are tracked legacy surface (see
  // `promiseChainAllowlist` comment). env-stub.ts stays excluded so its
  // bootstrap-only process.env / vi.stubEnv usage is not re-flagged here.
  {
    files: [
      "src/**/__tests__/**/*.ts",
      "src/**/*.test.ts",
      ...promiseChainAllowlist,
    ],
    ignores: exactTestPaths("restricted-syntax bootstrap exemptions", [
      "src/__tests__/env-stub.ts",
      "src/__tests__/global-setup-env.ts",
    ]),
    rules: {
      "no-restricted-syntax": ["error", ...restrictedSyntax],
    },
  },
  {
    files: ["src/**/__tests__/**/*.ts", "src/**/*.test.ts"],
    ignores: exactTestPaths("no-test-vi-mocks exemptions", [
      "src/__tests__/env-stub.ts",
      "src/__tests__/mocks.ts",
    ]),
    rules: {
      "api/no-test-vi-mocks": "error",
    },
  },
  {
    files: [
      "src/**/__tests__/**/*.ts",
      "src/**/*.test.ts",
      "src/test-fixtures/**/*.ts",
    ],
    rules: {
      "ccstate/no-test-delay": "error",
    },
  },
  {
    files: [
      "src/**/__tests__/**/*.ts",
      "src/**/*.test.ts",
      "src/test-fixtures/**/*.ts",
    ],
    rules: {
      "api/no-cross-test-time-staggering": "error",
      "api/no-global-sweep-test-routes": "error",
      "api/no-legacy-shared-state-markers": "error",
      "api/no-production-staff-entitlement-mutation": "error",
      "api/no-unowned-usage-pricing": "error",
    },
  },
  {
    ignores: ["**/dist/**", "**/dist-worker/**"],
  },
  ...oxlint.buildFromOxlintConfigFile("./.oxlintrc.json"),
  {
    files: [
      "src/lib/**/*.ts",
      "src/signals/commands/**/*.ts",
      "src/signals/computed/**/*.ts",
      "src/signals/external/**/*.ts",
      "src/signals/services/**/*.ts",
    ],
    ignores: [
      "src/**/__tests__/**/*.ts",
      "src/**/__benches__/**/*.ts",
      "src/**/*.bench.ts",
      "src/**/*.spec.ts",
      "src/**/*.suite.ts",
      "src/**/*.test.ts",
    ],
    rules: {
      "no-restricted-imports": [
        "error",
        {
          patterns: [
            {
              group: [
                "**/routes/*",
                "**/routes/**/*",
                "**/signals/route",
                "**/signals/route.ts",
                "**/signals/e2e-routes",
                "**/signals/e2e-routes.ts",
                "**/production-bootstrap",
                "**/production-bootstrap.ts",
              ],
              message: lowerLayerRouteImportMessage,
            },
          ],
        },
      ],
    },
  },
  {
    files: ["src/**/__tests__/**/*.ts", "src/**/*.test.ts"],
    rules: {
      "no-restricted-imports": [
        "error",
        {
          patterns: [
            {
              group: apiTestLoggerImportPatterns,
              message: apiTestLoggerImportMessage,
            },
          ],
        },
      ],
    },
  },
  {
    files: apiTestModuleFiles,
    plugins: { api: apiLintPlugin },
    rules: {
      "api/no-test-private-access": [
        "error",
        { infrastructure: apiTestInfrastructure },
      ],
      "api/no-test-credential-forging": "error",
    },
  },
  {
    files: ["src/**/*.ts", "scripts/**/*.ts"],
    plugins: { api: apiLintPlugin },
    rules: {
      "api/no-test-only-routes": "error",
      "api/test-control-allowlist": [
        "error",
        { controls: boundaryTestControls },
      ],
    },
  },
  // Diagnostics gate: API tests must not reach the logger or telemetry stubs
  // through `context.mocks`. This is the last `no-restricted-syntax` config for
  // the files it matches, so it carries `restrictedSyntax` forward; files in
  // `ignores` fall back to the shared test block above.
  {
    files: ["src/**/__tests__/**/*.ts", "src/**/*.test.ts"],
    ignores: exactTestPaths("diagnostics exemptions", [
      // Bootstrap-only module: it owns the process.env and vi.stubEnv usage
      // that `restrictedSyntax` bans everywhere else.
      "src/__tests__/env-stub.ts",
      "src/__tests__/global-setup-env.ts",
      // The stub definition site installs the logger and telemetry mocks that
      // this rule stops tests from reading; it asserts nothing itself.
      "src/__tests__/mocks.ts",
    ]),
    rules: {
      "no-restricted-syntax": [
        "error",
        ...restrictedSyntax,
        ...apiTestDiagnosticsSyntax,
      ],
    },
  },
  // Last `no-restricted-syntax` config for these files, so no later test
  // override can replace it. The ban has no file exceptions.
  {
    files: [
      "src/signals/services/**/__tests__/**/*.ts",
      "src/signals/services/**/*.test.ts",
      "src/signals/services/**/*.spec.ts",
      "src/signals/services/**/*.suite.ts",
      "src/signals/services/**/*.cases.ts",
    ],
    rules: {
      "no-restricted-syntax": [
        "error",
        { selector: "Program", message: apiServiceDirectoryTestMessage },
      ],
    },
  },
];
