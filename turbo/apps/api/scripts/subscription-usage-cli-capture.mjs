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
import { clearTimeout, setTimeout } from "node:timers";
import { checkServerIdentity, createSecureContext, TLSSocket } from "node:tls";
import { fileURLToPath, URL } from "node:url";

const scriptDir = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(scriptDir, "../../../..");
const buildTemplatePath = join(
  repoRoot,
  "crates/runner/scripts/build-template.sh",
);

export const DUMMY_CODEX_ACCESS_TOKEN = "parity-codex-access-token";
export const DUMMY_CODEX_ACCOUNT_ID = "parity-codex-account-id";
export const DUMMY_CODEX_IDEMPOTENCY_KEY =
  "11111111-2222-4333-8444-555555555555";
export const DUMMY_CLAUDE_ACCESS_TOKEN = "parity-claude-access-token";
export const DUMMY_AGY_ACCESS_TOKEN = "parity-agy-access-token";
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

export function syntheticCodexIdToken() {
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

export const PARITY_STATIC_RESPONSES = new Map([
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
    "GET https://cli-chat-proxy.grok.com/v1/billing",
    {
      config: {
        creditUsagePercent: 42.5,
        currentPeriod: {
          type: "WEEKLY",
          start: "2099-01-01T00:00:00Z",
          end: "2099-01-08T00:00:00Z",
        },
      },
    },
  ],
]);

// Only the CLIs use these during startup and eligibility checks. Keep them
// separate from PARITY_STATIC_RESPONSES so the API MSW harness skips them.
export const CLI_PREREQUISITE_RESPONSES = new Map([
  [
    "GET https://cli-chat-proxy.grok.com/v1/user",
    { userId: "parity-grok-user", email: "parity@example.com" },
  ],
  [
    "GET https://cli-chat-proxy.grok.com/v1/settings",
    { allow_access: true, subscription_tier: "supergrok" },
  ],
  [
    "GET https://www.googleapis.com/oauth2/v2/userinfo",
    { email: "parity@example.com" },
  ],
  [
    "POST https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
    { models: {} },
  ],
  [
    "POST https://daily-cloudcode-pa.googleapis.com/v1internal:fetchUserInfo",
    {},
  ],
]);

export function createCodexUsageBody(
  nowSeconds = Math.floor(Date.now() / 1000),
) {
  return {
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
  };
}

export async function readBuildTemplateCliVersions() {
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
    grokVersion: extract("GROK_VERSION"),
  };
}

function parseVersionOutput(command, args, env = process.env) {
  return execFileSync(command, args, {
    encoding: "utf8",
    env,
    stdio: ["ignore", "pipe", "pipe"],
  }).trim();
}

export async function readCliVersions() {
  const pinned = await readBuildTemplateCliVersions();
  return {
    pinned,
    installed: {
      codex: parseVersionOutput("codex", ["--version"]),
      claude: parseVersionOutput("claude", ["--version"]),
      agy: parseVersionOutput("agy", ["--version"], {
        ...process.env,
        AGY_CLI_DISABLE_AUTO_UPDATE: "true",
      }),
      grok: parseVersionOutput("grok", ["--version"], {
        ...process.env,
        GROK_DISABLE_AUTOUPDATER: "1",
      }),
    },
  };
}

async function createLoopbackTlsMaterial(dir) {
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
      "subjectAltName=DNS:chatgpt.com,DNS:api.anthropic.com,DNS:daily-cloudcode-pa.googleapis.com,DNS:cloudcode-pa.googleapis.com,DNS:oauth2.googleapis.com,DNS:www.googleapis.com,DNS:cli-chat-proxy.grok.com,DNS:localhost,IP:127.0.0.1",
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
    secureContext: createSecureContext({
      key: leafKeyPem,
      cert: leafCertPem,
      ca: caCertPem,
    }),
  };
}

function mockUsageResponse({ host, method, pathname }) {
  const key = `${method} https://${host}${pathname}`;
  if (key === "GET https://chatgpt.com/backend-api/wham/usage") {
    return { status: 200, body: createCodexUsageBody() };
  }
  const body =
    PARITY_STATIC_RESPONSES.get(key) ?? CLI_PREREQUISITE_RESPONSES.get(key);
  if (body !== undefined) {
    return { status: 200, body };
  }
  // Usage probes also see unrelated plugin discovery and telemetry.
  return {
    status: 404,
    body: {
      error: "unhandled_upstream_request",
      method,
      host,
      pathname,
    },
  };
}

function rejectPlainHttp(req, res) {
  req.resume();
  const payload = JSON.stringify({
    error: "method_not_allowed",
    method: req.method ?? "GET",
    url: req.url ?? "/",
  });
  res.writeHead(405, {
    "content-type": "application/json",
    "content-length": Buffer.byteLength(payload, "utf8"),
  });
  res.end(payload);
}

async function withCliProxy(options, capture) {
  const dir = await mkdtemp(join(tmpdir(), "usage-cli-parity-"));
  try {
    const tls = await createLoopbackTlsMaterial(dir);
    return await withConnectMitmProxy(tls, options, capture);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

async function withConnectMitmProxy(tlsMaterial, options, capture) {
  const { signal, respond, strict } = options;
  const captured = [];
  const unhandled = new Set();
  const sockets = new Set();

  const innerHttpServer = createHttpServer((req, res) => {
    // CONNECT supplies the host. Even a leading // belongs to the request path.
    const host = req.socket.__targetHost;
    const [pathname] = req.url.split("?", 1);
    const chunks = [];
    req.on("data", (chunk) => {
      chunks.push(chunk);
    });
    req.once("end", () => {
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const request = {
        method: req.method,
        url: `https://${host}${req.url}`,
        pathname,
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
      };
      captured.push(request);

      const reply = respond(request);
      if (!reply) {
        unhandled.add(`${request.method} https://${host}${request.pathname}`);
        res.writeHead(404).end();
        return;
      }
      const payload = reply.rawBody ?? JSON.stringify(reply.body);
      res.writeHead(reply.status, {
        "content-type": reply.contentType ?? "application/json",
        "content-length": Buffer.byteLength(payload, "utf8"),
        ...reply.headers,
      });
      res.end(payload);
    });
  });

  const proxyServer = createHttpServer((req, res) => {
    // Plain HTTP redirects reach the proxy directly, outside the CONNECT tunnel.
    if (strict) {
      const url = new URL(req.url, `http://${req.headers.host}`);
      unhandled.add(`${req.method} ${url.origin}${url.pathname}`);
    }
    rejectPlainHttp(req, res);
  });

  proxyServer.on("connection", (socket) => {
    sockets.add(socket);
    socket.once("close", () => {
      sockets.delete(socket);
    });
  });

  proxyServer.on("connect", (req, clientSocket, head) => {
    const target = new URL(`https://${req.url}`);
    clientSocket.write("HTTP/1.1 200 Connection Established\r\n\r\n");
    if (head.length > 0) {
      clientSocket.unshift(head);
    }

    const tlsSocket = new TLSSocket(clientSocket, {
      isServer: true,
      secureContext: tlsMaterial.secureContext,
    });
    // AGY can ignore a certificate mismatch before sending any HTTP request.
    if (
      strict &&
      checkServerIdentity(target.hostname, tlsSocket.getCertificate())
    ) {
      unhandled.add(`CONNECT ${target.hostname}:${target.port || 443}`);
    }
    tlsSocket.__targetHost = target.host;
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

  const errors = [];
  let result;
  try {
    proxyServer.listen(0, "127.0.0.1");
    await once(proxyServer, "listening");
    signal.throwIfAborted();
    const address = proxyServer.address();
    assert.ok(address && typeof address !== "string");
    const proxy = {
      proxyUrl: `http://127.0.0.1:${address.port}`,
      takeCaptured() {
        return captured.splice(0, captured.length);
      },
    };
    result = await capture(proxy, tlsMaterial);
  } catch (error) {
    errors.push(error);
  } finally {
    const closed = once(proxyServer, "close");
    proxyServer.close();
    innerHttpServer.close();
    for (const socket of sockets) {
      socket.destroy();
    }
    await closed;
  }

  // Check shutdown traffic without masking a failure from the CLI itself.
  if (unhandled.size) {
    errors.push(
      new Error(`Unhandled CLI requests: ${[...unhandled].join(", ")}`),
    );
  }
  throwCaptureErrors(errors);
  return result;
}

function throwCaptureErrors(errors) {
  if (errors.length === 1) {
    throw errors[0];
  }
  if (errors.length > 1) {
    throw new AggregateError(errors, errors.map(String).join("\n"));
  }
}

export function normalizeWireRequest(record) {
  const headers = {};
  for (const [key, value] of Object.entries(record.headers)) {
    const normalizedKey = key.toLowerCase();
    if (TRANSPORT_ONLY_HEADERS.has(normalizedKey)) {
      continue;
    }
    headers[normalizedKey] = value;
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

function createCliRpcClient(child, signal, onNotification) {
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
    failPending(new Error(`CLI failed to spawn: ${error.message}`));
  });
  child.once("exit", (code, exitSignal) => {
    failPending(
      new Error(
        `CLI exited unexpectedly (code=${code}, signal=${exitSignal}): ${stderr}`,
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
          `Invalid JSON from CLI: ${error instanceof Error ? error.message : String(error)}; line=${line}`,
        ),
      );
      return;
    }
    if (parsed.id === undefined) {
      onNotification?.(parsed);
    } else if (pendingResponses.has(parsed.id)) {
      const waiter = pendingResponses.get(parsed.id);
      pendingResponses.delete(parsed.id);
      waiter.resolve(parsed);
    }
  });

  const rpc = async (id, method, params) => {
    signal.throwIfAborted();
    if (fatalError) {
      throw fatalError;
    }
    const deferred = Promise.withResolvers();
    pendingResponses.set(id, deferred);
    const onAbort = () => {
      pendingResponses.delete(id);
      deferred.reject(
        new Error(`Timed out waiting for CLI RPC ${method}: ${stderr}`),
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
        `CLI RPC ${method} returned error: ${JSON.stringify(response.error)}`,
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

async function captureCodexCliRequests(proxy, tlsMaterial, clientInfo, signal) {
  const home = await mkdtemp(join(tlsMaterial.dir, "codex-"));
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

  const client = createCliRpcClient(child, signal);

  try {
    const guest = clientInfo.name === "vm0-guest-agent";
    await client.rpc(1, "initialize", {
      clientInfo,
      ...(guest
        ? { capabilities: { experimentalApi: true, requestAttestation: false } }
        : {}),
    });
    child.stdin.write(
      `${JSON.stringify({ jsonrpc: "2.0", method: "initialized", params: {} })}\n`,
    );
    await client.rpc(2, "account/rateLimits/read", {});
    if (!guest) {
      await client.rpc(3, "account/rateLimitResetCredit/consume", {
        idempotencyKey: DUMMY_CODEX_IDEMPOTENCY_KEY,
      });
    }
    child.stdin.end();
    await stopChild(child);
    return proxy.takeCaptured();
  } finally {
    client.close();
    await stopChild(child);
  }
}

async function captureGrokCliRequests(proxy, tlsMaterial, version, signal) {
  const home = await mkdtemp(join(tlsMaterial.dir, "grok-"));
  const issuer = "https://auth.x.ai";
  const clientId = `okou-${version}`;
  await writeFile(
    join(home, "auth.json"),
    JSON.stringify({
      [`${issuer}::${clientId}`]: {
        key: "parity-grok-access-token",
        auth_mode: "oidc",
        user_id: "",
        create_time: "1970-01-01T00:00:00Z",
        oidc_issuer: issuer,
        oidc_client_id: clientId,
        expires_at: "2099-01-01T00:00:00Z",
      },
    }),
    { mode: 0o600 },
  );
  const child = spawn("grok", ["agent", "--no-leader", "stdio"], {
    cwd: home,
    env: {
      PATH: process.env.PATH,
      HOME: home,
      GROK_HOME: home,
      GROK_OIDC_ISSUER: issuer,
      GROK_OIDC_CLIENT_ID: clientId,
      GROK_DISABLE_AUTOUPDATER: "1",
      HTTPS_PROXY: proxy.proxyUrl,
      HTTP_PROXY: proxy.proxyUrl,
      SSL_CERT_FILE: tlsMaterial.caCertPath,
    },
    stdio: ["pipe", "pipe", "pipe"],
  });
  const client = createCliRpcClient(child, signal);
  try {
    await client.rpc(1, "initialize", {
      protocolVersion: 1,
      clientCapabilities: {},
    });
    const session = await client.rpc(2, "session/new", {
      cwd: home,
      mcpServers: [],
    });
    const { result } = await client.rpc(3, "_x.ai/billing", {
      sessionId: session.result.sessionId,
    });
    // The CLI enriches the credit response with the tier from settings.
    assert.equal(
      result.subscription_tier,
      CLI_PREREQUISITE_RESPONSES.get(
        "GET https://cli-chat-proxy.grok.com/v1/settings",
      ).subscription_tier,
    );
    assert.deepEqual(
      result.config,
      PARITY_STATIC_RESPONSES.get(
        "GET https://cli-chat-proxy.grok.com/v1/billing",
      ).config,
    );
    return proxy.takeCaptured();
  } finally {
    client.close();
    await stopChild(child);
  }
}

async function captureClaudeCliRequests(proxy, tlsMaterial, signal) {
  const home = await mkdtemp(join(tlsMaterial.dir, "claude-"));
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
  }
}

async function antigravityEnv(home, proxy, tlsMaterial) {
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

  return {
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
  };
}

async function captureAntigravityCliRequests(proxy, tlsMaterial, signal) {
  const home = await mkdtemp(join(tlsMaterial.dir, "agy-"));
  const child = spawn("agy", ["usage", "--json"], {
    env: await antigravityEnv(home, proxy, tlsMaterial),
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
  }
}

export function captureAntigravityInference(signal, respond, model, text) {
  const options = { signal, respond, strict: true };
  return withCliProxy(options, async (proxy, tls) => {
    const home = await mkdtemp(join(tls.dir, "inference-agy-"));
    const env = await antigravityEnv(home, proxy, tls);
    const cwd = join(home, "workspace");
    await mkdir(cwd);
    const child = spawn(
      "agy",
      ["acp", "--disable-telemetry", "--include-default-customizations=false"],
      { cwd, env },
    );
    let answer = "";
    const client = createCliRpcClient(child, signal, (message) => {
      const update = message.params?.update;
      if (update?.sessionUpdate === "agent_message_chunk") {
        answer += update.content.text;
      }
    });
    try {
      await client.rpc(1, "initialize", {
        protocolVersion: 1,
        clientCapabilities: {},
      });
      const session = await client.rpc(2, "session/new", {
        cwd,
        mcpServers: [],
      });
      const { sessionId } = session.result;
      await client.rpc(3, "session/set_mode", {
        sessionId,
        modeId: "accept-edits",
      });
      await client.rpc(4, "session/set_config_option", {
        sessionId,
        configId: "model",
        value: model,
      });
      const { result } = await client.rpc(5, "session/prompt", {
        sessionId,
        prompt: [{ type: "text", text }],
      });
      await client.rpc(6, "session/close", { sessionId });
      return {
        answer,
        stopReason: result.stopReason,
        requests: proxy.takeCaptured(),
      };
    } finally {
      client.close();
      await stopChild(child);
    }
  });
}

export async function captureShippedCliUsageRequests(signal) {
  const pinned = await readBuildTemplateCliVersions();
  const options = { signal, respond: mockUsageResponse, strict: false };
  return withCliProxy(options, async (proxy, tlsMaterial) => {
    const codexCliRaw = await captureCodexCliRequests(
      proxy,
      tlsMaterial,
      { name: "codex_cli_rs", version: pinned.codexCliVersion },
      signal,
    );
    // app-server derives its User-Agent from the initializing client. Rust
    // substitutes the current Guest package version in the shared fixture.
    const codexGuestRaw = await captureCodexCliRequests(
      proxy,
      tlsMaterial,
      { name: "vm0-guest-agent", title: null, version: "parity-guest-version" },
      signal,
    );
    const claudeCliRaw = await captureClaudeCliRequests(
      proxy,
      tlsMaterial,
      signal,
    );
    const agyCliRaw = await captureAntigravityCliRequests(
      proxy,
      tlsMaterial,
      signal,
    );
    const grokCliRaw = await captureGrokCliRequests(
      proxy,
      tlsMaterial,
      pinned.grokVersion,
      signal,
    );
    return {
      pinned,
      codexCliRaw,
      codexGuestRaw,
      claudeCliRaw,
      agyCliRaw,
      grokCliRaw,
    };
  });
}
