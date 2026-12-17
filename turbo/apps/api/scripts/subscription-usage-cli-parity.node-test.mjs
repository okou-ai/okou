import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import {
  chmod,
  mkdir,
  mkdtemp,
  readFile,
  rm,
  writeFile,
} from "node:fs/promises";
import { createServer as createHttpServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import process from "node:process";
import { createInterface } from "node:readline";
import { test } from "node:test";
import { clearTimeout, setTimeout } from "node:timers";
import { createSecureContext, TLSSocket } from "node:tls";
import { fileURLToPath, URL } from "node:url";
import { getGlobalDispatcher, ProxyAgent, setGlobalDispatcher } from "undici";

import "../src/__tests__/global-setup-env.ts";
import { fetchAntigravitySubscriptionMetadata } from "../src/signals/services/antigravity-usage.service.ts";
import { fetchClaudeCodeSubscriptionMetadata } from "../src/signals/services/claude-code-usage.service.ts";
import { prepareCodexResetCreditExpiryRead } from "../src/signals/services/codex-reset-credit-expiry.service.ts";
import {
  consumeCodexRateLimitResetCredit,
  fetchCodexUsageMetadata,
} from "../src/signals/services/codex-usage.service.ts";

const scriptDir = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(scriptDir, "../../../..");
const buildTemplatePath = join(
  repoRoot,
  "crates/runner/scripts/build-template.sh",
);

const DUMMY_CODEX_ACCESS_TOKEN = "parity-codex-access-token";
const DUMMY_CODEX_ACCOUNT_ID = "parity-codex-account-id";
const DUMMY_CODEX_IDEMPOTENCY_KEY = "11111111-2222-4333-8444-555555555555";
const DUMMY_CLAUDE_ACCESS_TOKEN = "parity-claude-access-token";
const DUMMY_AGY_ACCESS_TOKEN = "parity-agy-access-token";
const DUMMY_AGY_PROJECT = "parity-project-123";

const TRANSPORT_ONLY_HEADERS = new Set([
  "host",
  "connection",
  "content-length",
  "transfer-encoding",
  "accept-encoding",
  "keep-alive",
  "proxy-connection",
]);

function base64UrlJson(value) {
  return Buffer.from(JSON.stringify(value), "utf8").toString("base64url");
}

function syntheticCodexIdToken() {
  const header = base64UrlJson({ alg: "none", typ: "JWT" });
  const payload = base64UrlJson({
    sub: "parity-codex-user",
    email: "parity@example.com",
    exp: 4_102_444_800,
    "https://api.openai.com/auth": {
      chatgpt_account_id: DUMMY_CODEX_ACCOUNT_ID,
      chatgpt_plan_type: "plus",
    },
  });
  return `${header}.${payload}.parity-signature`;
}

async function readBuildTemplateCliVersions() {
  const script = await readFile(buildTemplatePath, "utf8");
  const lines = script.split(/\r?\n/);
  const extract = (name) => {
    const prefix = `${name}="`;
    const line = lines.find((candidate) => {
      return candidate.startsWith(prefix) && candidate.endsWith('"');
    });
    assert.ok(line, `Expected ${name} in ${buildTemplatePath}`);
    return line.slice(prefix.length, -1);
  };
  return {
    claudeCodeVersion: extract("CLAUDE_CODE_VERSION"),
    codexCliVersion: extract("CODEX_CLI_VERSION"),
    agyVersion: extract("AGY_VERSION"),
  };
}

function parseVersionOutput(command, args, env = process.env) {
  return execFileSync(command, args, {
    encoding: "utf8",
    env,
    stdio: ["ignore", "pipe", "pipe"],
  }).trim();
}

async function createLoopbackTlsMaterial() {
  const dir = await mkdtemp(join(tmpdir(), "usage-cli-parity-tls-"));
  const caKeyPath = join(dir, "ca.key");
  const caCertPath = join(dir, "ca.crt");
  const leafKeyPath = join(dir, "leaf.key");
  const leafCsrPath = join(dir, "leaf.csr");
  const leafCertPath = join(dir, "leaf.crt");
  const extPath = join(dir, "leaf.ext");

  await writeFile(
    extPath,
    [
      "basicConstraints=critical,CA:FALSE",
      "keyUsage=critical,digitalSignature,keyEncipherment",
      "extendedKeyUsage=serverAuth",
      "subjectAltName=DNS:chatgpt.com,DNS:api.anthropic.com,DNS:daily-cloudcode-pa.googleapis.com,DNS:cloudcode-pa.googleapis.com,DNS:oauth2.googleapis.com,DNS:www.googleapis.com,DNS:localhost,IP:127.0.0.1",
    ].join("\n"),
    "utf8",
  );

  execFileSync(
    "openssl",
    [
      "req",
      "-x509",
      "-newkey",
      "rsa:2048",
      "-nodes",
      "-days",
      "1",
      "-subj",
      "/CN=okou-usage-parity-ca",
      "-addext",
      "basicConstraints=critical,CA:TRUE",
      "-addext",
      "keyUsage=critical,keyCertSign,cRLSign",
      "-keyout",
      caKeyPath,
      "-out",
      caCertPath,
    ],
    { stdio: "ignore" },
  );

  execFileSync(
    "openssl",
    [
      "req",
      "-newkey",
      "rsa:2048",
      "-nodes",
      "-subj",
      "/CN=chatgpt.com",
      "-keyout",
      leafKeyPath,
      "-out",
      leafCsrPath,
    ],
    { stdio: "ignore" },
  );

  execFileSync(
    "openssl",
    [
      "x509",
      "-req",
      "-in",
      leafCsrPath,
      "-CA",
      caCertPath,
      "-CAkey",
      caKeyPath,
      "-CAcreateserial",
      "-out",
      leafCertPath,
      "-days",
      "1",
      "-extfile",
      extPath,
    ],
    { stdio: "ignore" },
  );

  const [caCertPem, leafCertPem, leafKeyPem] = await Promise.all([
    readFile(caCertPath, "utf8"),
    readFile(leafCertPath, "utf8"),
    readFile(leafKeyPath, "utf8"),
  ]);

  return {
    dir,
    caCertPath,
    caCertPem,
    secureContext: createSecureContext({
      key: leafKeyPem,
      cert: leafCertPem,
      ca: caCertPem,
    }),
    async cleanup() {
      await rm(dir, { recursive: true, force: true });
    },
  };
}

const STATIC_UPSTREAM_RESPONSES = new Map([
  [
    "GET https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
    {
      credits: [
        {
          status: "available",
          expires_at: "2099-01-01T00:00:00Z",
        },
      ],
    },
  ],
  [
    "POST https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
    { code: "reset", windows_reset: 1 },
  ],
  [
    "GET https://api.anthropic.com/api/oauth/profile",
    {
      account: {
        uuid: "acc-parity-uuid",
        email: "parity@example.com",
        display_name: "Parity User",
        has_claude_max: true,
        has_claude_pro: false,
      },
      organization: {
        uuid: "org-parity-uuid",
        name: "Parity Org",
        organization_type: "claude_max",
        rate_limit_tier: "default_claude_max_5x",
      },
    },
  ],
  [
    "GET https://api.anthropic.com/api/oauth/usage",
    {
      five_hour: {
        utilization: 25,
        resets_at: "2099-01-01T05:00:00.000Z",
      },
      seven_day: {
        utilization: 40,
        resets_at: "2099-01-07T00:00:00.000Z",
      },
    },
  ],
  [
    "POST https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
    {
      cloudaicompanionProject: DUMMY_AGY_PROJECT,
      currentTier: { id: "standard-tier", name: "Google AI Pro" },
      paidTier: { id: "g1-pro-tier", name: "Google AI Pro" },
    },
  ],
  [
    "POST https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
    {
      groups: [
        {
          displayName: "Gemini",
          buckets: [
            {
              bucketId: "gemini-5h",
              displayName: "Gemini 5h",
              window: "5h",
              remainingFraction: 0.75,
              resetTime: "2099-01-01T05:00:00Z",
            },
          ],
        },
      ],
    },
  ],
  [
    "GET https://www.googleapis.com/oauth2/v2/userinfo",
    { email: "parity@example.com" },
  ],
]);

function mockCodexUsageResponse() {
  const nowSeconds = Math.floor(Date.now() / 1000);
  return {
    status: 200,
    body: {
      plan_type: "plus",
      rate_limit: {
        allowed: true,
        limit_reached: false,
        primary_window: {
          used_percent: 12,
          limit_window_seconds: 18_000,
          reset_after_seconds: 3600,
          reset_at: nowSeconds + 3600,
        },
        secondary_window: {
          used_percent: 34,
          limit_window_seconds: 604_800,
          reset_after_seconds: 86_400,
          reset_at: nowSeconds + 86_400,
        },
      },
      rate_limit_reset_credits: { available_count: 2 },
      credits: { has_credits: false, unlimited: false, balance: "0" },
    },
  };
}

function mockUpstreamResponse(host, method, pathname) {
  const key = `${method} https://${host}${pathname}`;
  if (key === "GET https://chatgpt.com/backend-api/wham/usage") {
    return mockCodexUsageResponse();
  }
  const body = STATIC_UPSTREAM_RESPONSES.get(key);
  return { status: 200, body: body ?? {} };
}

async function startConnectMitmProxy(tlsMaterial, signal) {
  const captured = [];
  const sockets = new Set();

  const innerHttpServer = createHttpServer((req, res) => {
    const rawHost =
      req.socket.__targetHost ??
      (typeof req.headers.host === "string" ? req.headers.host : "");
    const host = rawHost.replace(/:443$/, "");
    const urlPath = req.url ?? "/";
    const chunks = [];
    req.on("data", (chunk) => {
      chunks.push(chunk);
    });
    req.once("end", () => {
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const parsedUrl = new URL(urlPath, `https://${host}`);
      captured.push({
        method: req.method ?? "GET",
        url: `${parsedUrl.origin}${parsedUrl.pathname}${parsedUrl.search}`,
        pathname: parsedUrl.pathname,
        host,
        headers: Object.fromEntries(
          Object.entries(req.headers).map(([key, value]) => {
            return [
              key.toLowerCase(),
              Array.isArray(value) ? value.join(", ") : String(value ?? ""),
            ];
          }),
        ),
        rawBody,
      });

      const reply = mockUpstreamResponse(
        host,
        req.method ?? "GET",
        parsedUrl.pathname,
      );
      const payload = JSON.stringify(reply.body);
      res.writeHead(reply.status, {
        "content-type": "application/json",
        "content-length": Buffer.byteLength(payload, "utf8"),
      });
      res.end(payload);
    });
  });

  const proxyServer = createHttpServer((req, res) => {
    req.resume();
    res.writeHead(200, { "content-type": "application/json" });
    res.end("{}");
  });

  proxyServer.on("connection", (socket) => {
    sockets.add(socket);
    socket.once("close", () => {
      sockets.delete(socket);
    });
  });

  proxyServer.on("connect", (req, clientSocket, head) => {
    sockets.add(clientSocket);
    clientSocket.once("close", () => {
      sockets.delete(clientSocket);
    });
    const targetHost = (req.url ?? "").replace(/:443$/, "");
    clientSocket.write("HTTP/1.1 200 Connection Established\r\n\r\n");
    if (head.length > 0) {
      clientSocket.unshift(head);
    }

    const tlsSocket = new TLSSocket(clientSocket, {
      isServer: true,
      secureContext: tlsMaterial.secureContext,
    });
    tlsSocket.__targetHost = targetHost;
    sockets.add(tlsSocket);
    tlsSocket.once("close", () => {
      sockets.delete(tlsSocket);
    });
    tlsSocket.on("error", () => {
      tlsSocket.destroy();
    });
    clientSocket.on("error", () => {
      tlsSocket.destroy();
    });

    innerHttpServer.emit("connection", tlsSocket);
  });

  proxyServer.listen(0, "127.0.0.1");
  await once(proxyServer, "listening", { signal });
  const address = proxyServer.address();
  assert.ok(address && typeof address !== "string");

  return {
    proxyUrl: `http://127.0.0.1:${address.port}`,
    takeCaptured() {
      return captured.splice(0, captured.length);
    },
    async close() {
      const closed = once(proxyServer, "close");
      proxyServer.close();
      innerHttpServer.close();
      for (const socket of sockets) {
        socket.destroy();
      }
      await closed;
    },
  };
}

function normalizeRequest(record, options) {
  const headers = {};
  for (const [key, value] of Object.entries(record.headers)) {
    if (TRANSPORT_ONLY_HEADERS.has(key)) {
      continue;
    }
    if (options.isApiFetch) {
      if (key === "accept-language" && value === "*") {
        continue;
      }
      if (key === "sec-fetch-mode" && value === "cors") {
        continue;
      }
      if (
        options.stripFetchDefaultAccept &&
        key === "accept" &&
        value === "*/*"
      ) {
        continue;
      }
    }
    headers[key] = value;
  }
  const sortedHeaders = Object.fromEntries(
    Object.entries(headers).sort(([left], [right]) => {
      return left.localeCompare(right);
    }),
  );
  const body = record.rawBody.trim() ? JSON.parse(record.rawBody) : null;
  return {
    method: record.method,
    url: record.url,
    headers: sortedHeaders,
    body,
  };
}

function findCaptured(
  records,
  method,
  url,
  label,
  { allowMultiple = false } = {},
) {
  const matches = records.filter((record) => {
    return record.method === method && record.url === url;
  });
  if (allowMultiple) {
    assert.ok(
      matches.length >= 1,
      `Expected at least 1 ${label} request for ${method} ${url}, got 0. Captured: ${JSON.stringify(
        records.map((item) => {
          return `${item.method} ${item.url}`;
        }),
      )}`,
    );
  } else {
    assert.equal(
      matches.length,
      1,
      `Expected exactly 1 ${label} request for ${method} ${url}, got ${matches.length}. Captured: ${JSON.stringify(
        records.map((item) => {
          return `${item.method} ${item.url}`;
        }),
      )}`,
    );
  }
  return matches;
}

async function stopChild(child) {
  if (child.exitCode !== null || child.signalCode !== null) {
    return;
  }
  child.kill("SIGTERM");
  const timer = setTimeout(() => {
    if (child.exitCode === null && child.signalCode === null) {
      child.kill("SIGKILL");
    }
  }, 3000);
  try {
    await once(child, "exit");
  } finally {
    clearTimeout(timer);
  }
}

function createCodexRpcClient(child, signal) {
  let stderr = "";
  let fatalError = null;
  const pendingResponses = new Map();
  const failPending = (error) => {
    fatalError ??= error;
    for (const waiter of pendingResponses.values()) {
      waiter.reject(fatalError);
    }
    pendingResponses.clear();
  };

  child.stderr.on("data", (chunk) => {
    stderr += chunk.toString("utf8");
  });
  child.once("error", (error) => {
    failPending(
      new Error(`codex app-server failed to spawn: ${error.message}`),
    );
  });
  child.once("exit", (code, exitSignal) => {
    failPending(
      new Error(
        `codex app-server exited unexpectedly (code=${code}, signal=${exitSignal}): ${stderr}`,
      ),
    );
  });

  const rl = createInterface({ input: child.stdout });
  rl.on("line", (line) => {
    if (!line.trim()) {
      return;
    }
    let parsed;
    try {
      parsed = JSON.parse(line);
    } catch (error) {
      failPending(
        new Error(
          `Invalid JSON from codex app-server: ${error instanceof Error ? error.message : String(error)}; line=${line}`,
        ),
      );
      return;
    }
    if (parsed.id !== undefined && pendingResponses.has(parsed.id)) {
      const waiter = pendingResponses.get(parsed.id);
      pendingResponses.delete(parsed.id);
      waiter.resolve(parsed);
    }
  });

  const rpc = async (id, method, params) => {
    if (fatalError) {
      throw fatalError;
    }
    const deferred = Promise.withResolvers();
    pendingResponses.set(id, deferred);
    const onAbort = () => {
      pendingResponses.delete(id);
      deferred.reject(
        new Error(`Timed out waiting for codex RPC ${method}: ${stderr}`),
      );
    };
    signal.addEventListener("abort", onAbort, { once: true });
    child.stdin.write(
      `${JSON.stringify({ jsonrpc: "2.0", id, method, params })}\n`,
    );
    try {
      const response = await deferred.promise;
      assert.equal(
        response.error,
        undefined,
        `Codex app-server RPC ${method} returned error: ${JSON.stringify(response.error)}`,
      );
      return response;
    } finally {
      signal.removeEventListener("abort", onAbort);
    }
  };

  return {
    rpc,
    close() {
      rl.close();
    },
  };
}

async function captureCodexCliRequests(
  proxy,
  tlsMaterial,
  codexCliVersion,
  signal,
) {
  const home = await mkdtemp(join(tmpdir(), "usage-cli-parity-codex-"));
  const codexHome = join(home, ".codex");
  await mkdir(codexHome, { recursive: true });
  await writeFile(
    join(codexHome, "auth.json"),
    JSON.stringify({
      auth_mode: "chatgpt",
      tokens: {
        id_token: syntheticCodexIdToken(),
        access_token: DUMMY_CODEX_ACCESS_TOKEN,
        refresh_token: "parity-codex-refresh-token",
        account_id: DUMMY_CODEX_ACCOUNT_ID,
      },
      last_refresh: "2026-12-16T00:00:00Z",
    }),
    "utf8",
  );

  // Explicit minimal env without terminal variables so Codex deterministically
  // reports `unknown` as its terminal token on Ubuntu 24.04 x86_64.
  const child = spawn("codex", ["app-server"], {
    env: {
      PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
      HOME: home,
      CODEX_HOME: codexHome,
      HTTPS_PROXY: proxy.proxyUrl,
      HTTP_PROXY: proxy.proxyUrl,
      https_proxy: proxy.proxyUrl,
      http_proxy: proxy.proxyUrl,
      NO_PROXY: "",
      no_proxy: "",
      SSL_CERT_FILE: tlsMaterial.caCertPath,
    },
    stdio: ["pipe", "pipe", "pipe"],
  });

  const client = createCodexRpcClient(child, signal);

  try {
    await client.rpc(1, "initialize", {
      clientInfo: { name: "codex_cli_rs", version: codexCliVersion },
    });
    child.stdin.write(
      `${JSON.stringify({ jsonrpc: "2.0", method: "initialized", params: {} })}\n`,
    );
    await client.rpc(2, "account/rateLimits/read", {});
    await client.rpc(3, "account/rateLimitResetCredit/consume", {
      idempotencyKey: DUMMY_CODEX_IDEMPOTENCY_KEY,
    });
    child.stdin.end();
    await stopChild(child);
    return proxy.takeCaptured();
  } finally {
    client.close();
    await stopChild(child);
    await rm(home, { recursive: true, force: true });
  }
}

async function captureClaudeCliRequests(proxy, tlsMaterial, signal) {
  const home = await mkdtemp(join(tmpdir(), "usage-cli-parity-claude-"));
  const claudeDir = join(home, ".claude");
  await mkdir(claudeDir, { recursive: true });
  const credentialsPath = join(claudeDir, ".credentials.json");
  await writeFile(
    credentialsPath,
    JSON.stringify({
      claudeAiOauth: {
        accessToken: DUMMY_CLAUDE_ACCESS_TOKEN,
        refreshToken: "parity-claude-refresh-token",
        expiresAt: 4_102_444_800_000,
        scopes: ["user:inference", "user:profile"],
        subscriptionType: "max",
      },
    }),
    "utf8",
  );
  await chmod(credentialsPath, 0o600);

  const child = spawn("claude", ["-p", "/usage", "--no-session-persistence"], {
    env: {
      PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
      HOME: home,
      CLAUDE_CONFIG_DIR: claudeDir,
      HTTPS_PROXY: proxy.proxyUrl,
      HTTP_PROXY: proxy.proxyUrl,
      https_proxy: proxy.proxyUrl,
      http_proxy: proxy.proxyUrl,
      NO_PROXY: "",
      no_proxy: "",
      SSL_CERT_FILE: tlsMaterial.caCertPath,
      NODE_EXTRA_CA_CERTS: tlsMaterial.caCertPath,
      DISABLE_AUTOUPDATER: "1",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  let stdout = "";
  let stderr = "";
  child.stdout.on("data", (chunk) => {
    stdout += chunk.toString("utf8");
  });
  child.stderr.on("data", (chunk) => {
    stderr += chunk.toString("utf8");
  });

  try {
    const [code] = await once(child, "exit", { signal });
    const records = proxy.takeCaptured();
    assert.ok(
      records.some((item) => {
        return item.url === "https://api.anthropic.com/api/oauth/profile";
      }) &&
        records.some((item) => {
          return item.url === "https://api.anthropic.com/api/oauth/usage";
        }),
      `Expected claude CLI (exit=${code}) to call both /api/oauth/profile and /api/oauth/usage. stdout=${stdout} stderr=${stderr}`,
    );
    return records;
  } finally {
    await stopChild(child);
    await rm(home, { recursive: true, force: true });
  }
}

async function captureAntigravityCliRequests(proxy, tlsMaterial, signal) {
  const home = await mkdtemp(join(tmpdir(), "usage-cli-parity-agy-"));
  const agyDir = join(home, ".gemini/antigravity-cli");
  await mkdir(agyDir, { recursive: true });
  const agyTokenPath = join(agyDir, "antigravity-oauth-token");
  const token = {
    access_token: DUMMY_AGY_ACCESS_TOKEN,
    refresh_token: "parity-agy-refresh-token",
    token_type: "Bearer",
    expiry: "2099-01-01T00:00:00Z",
  };
  await writeFile(
    agyTokenPath,
    JSON.stringify({
      ...token,
      token,
      auth_method: "consumer",
    }),
    "utf8",
  );
  await chmod(agyTokenPath, 0o600);

  const child = spawn("agy", ["usage", "--json"], {
    env: {
      PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
      HOME: home,
      USE_AICODE: "false",
      AGY_CLI_DISABLE_AUTO_UPDATE: "true",
      HTTPS_PROXY: proxy.proxyUrl,
      HTTP_PROXY: proxy.proxyUrl,
      https_proxy: proxy.proxyUrl,
      http_proxy: proxy.proxyUrl,
      NO_PROXY: "",
      no_proxy: "",
      SSL_CERT_FILE: tlsMaterial.caCertPath,
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  let stdout = "";
  let stderr = "";
  child.stdout.on("data", (chunk) => {
    stdout += chunk.toString("utf8");
  });
  child.stderr.on("data", (chunk) => {
    stderr += chunk.toString("utf8");
  });

  try {
    const [code] = await once(child, "exit", { signal });
    assert.equal(
      code,
      0,
      `agy usage --json failed with exit=${code}: stdout=${stdout} stderr=${stderr}`,
    );
    return proxy.takeCaptured();
  } finally {
    await stopChild(child);
    await rm(home, { recursive: true, force: true });
  }
}

async function withProxyFetchDispatcher(proxyUrl, caCertPem, run) {
  void globalThis.Request;
  const original = getGlobalDispatcher();
  const dispatcherKeys = [
    Symbol.for("undici.globalDispatcher.1"),
    Symbol.for("undici.globalDispatcher.2"),
  ];
  const originalNative = dispatcherKeys.map((key) => {
    return globalThis[key];
  });
  const agent = new ProxyAgent({
    uri: proxyUrl,
    requestTls: { ca: caCertPem },
  });
  setGlobalDispatcher(agent);
  for (const key of dispatcherKeys) {
    if (globalThis[key] !== undefined) {
      globalThis[key] = agent;
    }
  }
  try {
    return await run();
  } finally {
    setGlobalDispatcher(original);
    for (const [index, key] of dispatcherKeys.entries()) {
      if (originalNative[index] !== undefined) {
        globalThis[key] = originalNative[index];
      }
    }
    await agent.close();
  }
}

test("installed CLIs match pinned versions in crates/runner/scripts/build-template.sh", async () => {
  const pinned = await readBuildTemplateCliVersions();
  const codexOutput = parseVersionOutput("codex", ["--version"]);
  const claudeOutput = parseVersionOutput("claude", ["--version"]);
  const agyOutput = parseVersionOutput("agy", ["--version"], {
    ...process.env,
    AGY_CLI_DISABLE_AUTO_UPDATE: "true",
  });

  assert.equal(codexOutput, `codex-cli ${pinned.codexCliVersion}`);
  assert.ok(
    claudeOutput.startsWith(`${pinned.claudeCodeVersion} `) ||
      claudeOutput === pinned.claudeCodeVersion,
    `Expected claude --version to match ${pinned.claudeCodeVersion}, got: ${claudeOutput}`,
  );
  assert.equal(agyOutput, pinned.agyVersion);
});

async function captureApiRequests(proxy, tlsMaterial, signal) {
  return await withProxyFetchDispatcher(
    proxy.proxyUrl,
    tlsMaterial.caCertPem,
    async () => {
      const codexUsage = await fetchCodexUsageMetadata(
        {
          accessToken: DUMMY_CODEX_ACCESS_TOKEN,
          accountId: DUMMY_CODEX_ACCOUNT_ID,
          readResetCreditExpiry: prepareCodexResetCreditExpiryRead(
            { orgId: "parity-org", userId: "parity-user" },
            "connect",
          ),
        },
        signal,
      );
      assert.equal(codexUsage.planType, "plus");
      assert.equal(codexUsage.subscriptionResetCredits, 2);
      assert.equal(
        codexUsage.subscriptionResetCreditsNextExpiresAt?.toISOString(),
        "2099-01-01T00:00:00.000Z",
      );

      const consume = await consumeCodexRateLimitResetCredit(
        {
          accessToken: DUMMY_CODEX_ACCESS_TOKEN,
          accountId: DUMMY_CODEX_ACCOUNT_ID,
          idempotencyKey: DUMMY_CODEX_IDEMPOTENCY_KEY,
        },
        signal,
      );
      assert.equal(consume.outcome, "reset");

      const claudeUsage = await fetchClaudeCodeSubscriptionMetadata(
        { accessToken: DUMMY_CLAUDE_ACCESS_TOKEN },
        signal,
      );
      assert.equal(claudeUsage?.planType, "max");
      assert.equal(claudeUsage?.usageResolved, true);
      assert.equal(claudeUsage?.subscriptionUsage?.fiveHour?.usedPercent, 25);

      const agyUsage = await fetchAntigravitySubscriptionMetadata(
        { accessToken: DUMMY_AGY_ACCESS_TOKEN },
        signal,
      );
      assert.equal(agyUsage?.planType, "pro");
      assert.equal(agyUsage?.subscriptionUsage?.fiveHour?.usedPercent, 25);

      return proxy.takeCaptured();
    },
  );
}

function assertEndpointsParity({
  codexCliRaw,
  claudeCliRaw,
  agyCliRaw,
  apiRaw,
}) {
  const endpoints = [
    {
      label: "Codex usage",
      method: "GET",
      url: "https://chatgpt.com/backend-api/wham/usage",
      cliRecords: codexCliRaw,
      stripFetchDefaultAccept: false,
      allowMultipleCli: false,
    },
    {
      label: "Codex reset credits",
      method: "GET",
      url: "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
      cliRecords: codexCliRaw,
      stripFetchDefaultAccept: false,
      allowMultipleCli: false,
    },
    {
      label: "Codex reset credit consume",
      method: "POST",
      url: "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
      cliRecords: codexCliRaw,
      stripFetchDefaultAccept: false,
      allowMultipleCli: false,
    },
    {
      label: "Claude Code profile",
      method: "GET",
      url: "https://api.anthropic.com/api/oauth/profile",
      cliRecords: claudeCliRaw,
      stripFetchDefaultAccept: false,
      allowMultipleCli: false,
    },
    {
      label: "Claude Code usage",
      method: "GET",
      url: "https://api.anthropic.com/api/oauth/usage",
      cliRecords: claudeCliRaw,
      stripFetchDefaultAccept: false,
      allowMultipleCli: false,
    },
    {
      label: "Antigravity loadCodeAssist",
      method: "POST",
      url: "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
      cliRecords: agyCliRaw,
      stripFetchDefaultAccept: true,
      allowMultipleCli: true,
    },
    {
      label: "Antigravity retrieveUserQuotaSummary",
      method: "POST",
      url: "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
      cliRecords: agyCliRaw,
      stripFetchDefaultAccept: true,
      allowMultipleCli: true,
    },
  ];

  for (const endpoint of endpoints) {
    const cliRequests = findCaptured(
      endpoint.cliRecords,
      endpoint.method,
      endpoint.url,
      `${endpoint.label} CLI`,
      { allowMultiple: endpoint.allowMultipleCli },
    ).map((record) => {
      return normalizeRequest(record, {
        isApiFetch: false,
        stripFetchDefaultAccept: false,
      });
    });
    const [apiRecord] = findCaptured(
      apiRaw,
      endpoint.method,
      endpoint.url,
      `${endpoint.label} API`,
    );
    const apiRequest = normalizeRequest(apiRecord, {
      isApiFetch: true,
      stripFetchDefaultAccept: endpoint.stripFetchDefaultAccept,
    });
    for (const cliRequest of cliRequests) {
      assert.deepEqual(
        apiRequest,
        cliRequest,
        `Wire parity mismatch for ${endpoint.label} (${endpoint.method} ${endpoint.url})`,
      );
    }
  }
}

test(
  "direct API subscription usage requests match shipped Codex, Claude Code, and Antigravity CLIs on the wire",
  { timeout: 60_000 },
  async (t) => {
    const pinned = await readBuildTemplateCliVersions();
    const tlsMaterial = await createLoopbackTlsMaterial();
    const proxy = await startConnectMitmProxy(tlsMaterial, t.signal);

    try {
      const codexCliRaw = await captureCodexCliRequests(
        proxy,
        tlsMaterial,
        pinned.codexCliVersion,
        t.signal,
      );
      const claudeCliRaw = await captureClaudeCliRequests(
        proxy,
        tlsMaterial,
        t.signal,
      );
      const agyCliRaw = await captureAntigravityCliRequests(
        proxy,
        tlsMaterial,
        t.signal,
      );
      const apiRaw = await captureApiRequests(proxy, tlsMaterial, t.signal);
      assertEndpointsParity({ codexCliRaw, claudeCliRaw, agyCliRaw, apiRaw });
    } finally {
      await proxy.close();
      await tlsMaterial.cleanup();
    }
  },
);
