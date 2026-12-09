import { spawn } from "node:child_process";
import { chmod, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

const FIVE_HOUR_SECONDS = 5 * 60 * 60;
const WEEK_SECONDS = 7 * 24 * 60 * 60;
const DAY_SECONDS = 24 * 60 * 60;
const HOUR_SECONDS = 60 * 60;
const MINUTE_SECONDS = 60;

const DEFAULT_TIMEOUT_MS = 25_000;
const ACCESS_PLACEHOLDER_EXPIRY_TIMESTAMP = 7_258_118_400;
const CODEX_REFRESH_NOOP_URL = "http://127.0.0.1:1/blocked";

function clampPercent(value) {
  if (!Number.isFinite(value)) {
    return null;
  }
  const clamped = Math.max(0, Math.min(100, value));
  return Math.round(clamped * 10) / 10;
}

function nonEmptyString(value) {
  if (typeof value !== "string") {
    return null;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function parseIsoTimestamp(value) {
  if (typeof value === "number" && Number.isFinite(value) && value > 0) {
    const ms = value >= 1_000_000_000_000 ? value : value * 1000;
    const date = new Date(ms);
    return Number.isNaN(date.getTime()) || date.getTime() <= 0
      ? null
      : date.toISOString();
  }
  const text = nonEmptyString(value);
  if (!text) {
    return null;
  }
  const parsed = Date.parse(text);
  if (Number.isNaN(parsed) || parsed <= 0) {
    return null;
  }
  return new Date(parsed).toISOString();
}

function usageWindowFromUsedPercent(usedPercent, resetAt, windowSeconds) {
  const used = clampPercent(usedPercent);
  if (used === null) {
    return null;
  }
  const remaining = clampPercent(100 - used);
  if (remaining === null) {
    return null;
  }
  return {
    usedPercent: used,
    remainingPercent: remaining,
    resetAt: resetAt ?? null,
    windowSeconds,
  };
}

function usageWindowFromRemainingFraction(fraction, resetAt, windowSeconds) {
  if (typeof fraction !== "number" || !Number.isFinite(fraction)) {
    return null;
  }
  const clamped = Math.max(0, Math.min(1, fraction));
  const remainingPercent = Math.round(clamped * 1000) / 10;
  const usedPercent = Math.round((1 - clamped) * 1000) / 10;
  return {
    usedPercent,
    remainingPercent,
    resetAt: resetAt ?? null,
    windowSeconds,
  };
}

function formatWindowDuration(seconds) {
  if (!Number.isFinite(seconds) || seconds <= 0) {
    return null;
  }
  if (seconds % WEEK_SECONDS === 0) {
    const weeks = seconds / WEEK_SECONDS;
    return weeks === 1 ? "weekly" : `${weeks}-week window`;
  }
  if (seconds % DAY_SECONDS === 0) {
    const days = seconds / DAY_SECONDS;
    return days === 1 ? "daily" : `${days}-day window`;
  }
  if (seconds % HOUR_SECONDS === 0) {
    const hours = seconds / HOUR_SECONDS;
    return hours === 1 ? "hourly" : `${hours}-hour window`;
  }
  if (seconds % MINUTE_SECONDS === 0) {
    const minutes = seconds / MINUTE_SECONDS;
    return `${minutes}-minute window`;
  }
  return `${Math.round(seconds)}-second window`;
}

function deriveResetMetadata(usage) {
  if (usage?.weekly?.resetAt) {
    return {
      subscriptionResetPeriod:
        formatWindowDuration(usage.weekly.windowSeconds) ?? "weekly",
      subscriptionNextResetAt: usage.weekly.resetAt,
    };
  }
  if (usage?.fiveHour?.resetAt) {
    return {
      subscriptionResetPeriod:
        formatWindowDuration(usage.fiveHour.windowSeconds) ?? "5-hour window",
      subscriptionNextResetAt: usage.fiveHour.resetAt,
    };
  }
  return {
    subscriptionResetPeriod: null,
    subscriptionNextResetAt: null,
  };
}

function isAuthErrorText(text) {
  if (!text) {
    return false;
  }
  return /unauthenticated|unauthorized|authentication required|invalid_grant|invalid token|not logged in|401|token expired/i.test(
    text,
  );
}

async function withTempHome(fn) {
  const dir = await mkdtemp(join(tmpdir(), "okou-probe-"));
  await chmod(dir, 0o700);
  try {
    return await fn(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

function safeBaseEnv(tmpHome, extra = {}) {
  return {
    PATH:
      process.env.PATH ??
      "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
    HOME: tmpHome,
    XDG_CONFIG_HOME: join(tmpHome, ".config"),
    XDG_CACHE_HOME: join(tmpHome, ".cache"),
    XDG_DATA_HOME: join(tmpHome, ".local", "share"),
    LANG: "C.UTF-8",
    ...extra,
  };
}

function decodeJwtPayload(token) {
  const text = nonEmptyString(token);
  if (!text) {
    return null;
  }
  const segments = text.split(".");
  if (segments.length !== 3 || !segments[1]) {
    return null;
  }
  try {
    const json = Buffer.from(segments[1], "base64url").toString("utf8");
    const parsed = JSON.parse(json);
    return parsed && typeof parsed === "object" ? parsed : null;
  } catch {
    return null;
  }
}

function extractEmailFromIdToken(idToken) {
  const payload = decodeJwtPayload(idToken);
  if (!payload) {
    return null;
  }
  const direct = nonEmptyString(payload.email);
  if (direct) {
    return direct;
  }
  const profile = payload["https://api.openai.com/profile"];
  if (profile && typeof profile === "object") {
    return nonEmptyString(profile.email);
  }
  return null;
}

function buildPlaceholderCodexIdToken(accountId) {
  const nowSecs = Math.floor(Date.now() / 1000);
  const header = Buffer.from(
    JSON.stringify({ alg: "HS256", typ: "JWT" }),
  ).toString("base64url");
  const payload = Buffer.from(
    JSON.stringify({
      "https://api.openai.com/auth": {
        chatgpt_account_id: accountId,
        chatgpt_plan_type: "plus",
        chatgpt_user_id: "okou-probe",
        chatgpt_account_is_fedramp: false,
      },
      iat: nowSecs,
      exp: ACCESS_PLACEHOLDER_EXPIRY_TIMESTAMP,
    }),
  ).toString("base64url");
  return `${header}.${payload}.okou-probe-signature`;
}

function killChildSafely(child) {
  if (!child || child.exitCode !== null || child.killed) {
    return;
  }
  try {
    child.kill("SIGTERM");
  } catch {
    // Ignore kill race when process already exited.
  }
  const timer = setTimeout(() => {
    if (child.exitCode === null) {
      try {
        child.kill("SIGKILL");
      } catch {
        // Ignore kill race.
      }
    }
  }, 1500);
  timer.unref?.();
}

function spawnBuffered(command, args, options) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, {
      env: options.env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    const stdoutChunks = [];
    const stderrChunks = [];
    let settled = false;

    const timer = setTimeout(() => {
      if (settled) {
        return;
      }
      settled = true;
      killChildSafely(child);
      reject(new Error(`${command} timed out after ${options.timeoutMs}ms`));
    }, options.timeoutMs);

    child.stdout.on("data", (chunk) => {
      stdoutChunks.push(chunk);
    });
    child.stderr.on("data", (chunk) => {
      stderrChunks.push(chunk);
    });
    child.on("error", (err) => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      reject(err);
    });
    child.on("close", (code) => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      resolve({
        code: code ?? -1,
        stdout: Buffer.concat(stdoutChunks).toString("utf8"),
        stderr: Buffer.concat(stderrChunks).toString("utf8"),
      });
    });
  });
}

function classifyAntigravityBucket(bucket) {
  const window = nonEmptyString(bucket?.window)?.toLowerCase() ?? "";
  const id = nonEmptyString(bucket?.id)?.toLowerCase() ?? "";
  const name = nonEmptyString(bucket?.name)?.toLowerCase() ?? "";
  if (
    window === "5h" ||
    window === "five_hour" ||
    id.includes("5h") ||
    name.includes("five hour")
  ) {
    return "fiveHour";
  }
  if (window === "weekly" || id.includes("weekly") || name.includes("weekly")) {
    return "weekly";
  }
  return null;
}

function isGeminiAntigravityGroup(group) {
  const name = nonEmptyString(group?.name)?.toLowerCase() ?? "";
  if (name.includes("gemini")) {
    return true;
  }
  const buckets = Array.isArray(group?.buckets) ? group.buckets : [];
  return buckets.some((b) => {
    return (nonEmptyString(b?.id)?.toLowerCase() ?? "").startsWith("gemini");
  });
}

function pickTighterWindow(current, candidate) {
  if (!current || candidate.remainingPercent < current.remainingPercent) {
    return candidate;
  }
  return current;
}

function collectAntigravityBuckets(targetGroups) {
  let fiveHour = null;
  let weekly = null;
  for (const group of targetGroups) {
    const buckets = Array.isArray(group?.buckets) ? group.buckets : [];
    for (const bucket of buckets) {
      const kind = classifyAntigravityBucket(bucket);
      const fraction = bucket?.remaining_fraction;
      if (!kind || typeof fraction !== "number" || !Number.isFinite(fraction)) {
        continue;
      }
      const candidate = usageWindowFromRemainingFraction(
        fraction,
        parseIsoTimestamp(bucket?.reset_time),
        kind === "fiveHour" ? FIVE_HOUR_SECONDS : WEEK_SECONDS,
      );
      if (!candidate) {
        continue;
      }
      if (kind === "fiveHour") {
        fiveHour = pickTighterWindow(fiveHour, candidate);
      } else {
        weekly = pickTighterWindow(weekly, candidate);
      }
    }
  }
  return { fiveHour, weekly };
}

export function parseAntigravityUsageOutput(stdout) {
  let parsed;
  try {
    parsed = JSON.parse(stdout);
  } catch {
    return null;
  }
  const groups = parsed?.command?.data?.groups;
  if (!Array.isArray(groups)) {
    return null;
  }
  const geminiGroups = groups.filter(isGeminiAntigravityGroup);
  const targetGroups = geminiGroups.length > 0 ? geminiGroups : groups;
  const { fiveHour, weekly } = collectAntigravityBuckets(targetGroups);

  if (!fiveHour && !weekly) {
    return null;
  }
  const subscriptionUsage = { fiveHour, weekly };
  return {
    ...deriveResetMetadata(subscriptionUsage),
    subscriptionUsage,
  };
}

export async function probeAntigravityUsage({ accessToken }, options = {}) {
  const agyBin = options.agyBin ?? process.env.OKOU_PROBE_AGY_BIN ?? "agy";
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;

  return await withTempHome(async (tmpHome) => {
    const configDir = join(tmpHome, ".gemini", "antigravity-cli");
    await mkdir(configDir, { recursive: true, mode: 0o700 });
    await chmod(configDir, 0o700);

    const tokenBody = {
      access_token: accessToken,
      refresh_token: "okou-antigravity-local-refresh-placeholder",
      token_type: "Bearer",
      expiry: "2099-01-01T00:00:00Z",
    };
    const tokenPayload = JSON.stringify({
      ...tokenBody,
      token: tokenBody,
      auth_method: "consumer",
    });
    const tokenPath = join(configDir, "antigravity-oauth-token");
    await writeFile(tokenPath, tokenPayload, { mode: 0o600 });

    let result;
    try {
      result = await spawnBuffered(agyBin, ["usage", "--json"], {
        env: safeBaseEnv(tmpHome, {
          AGY_CLI_DISABLE_AUTO_UPDATE: "true",
        }),
        timeoutMs,
      });
    } catch (error) {
      return {
        status: "error",
        errorCode: "cli_exec_failed",
        message:
          error instanceof Error ? error.message : "agy execution failed",
      };
    }

    if (result.code !== 0) {
      const combined = `${result.stderr}\n${result.stdout}`.trim();
      if (isAuthErrorText(combined)) {
        return {
          status: "auth_error",
          errorCode: "auth_rejected",
          message: "Antigravity CLI rejected credentials",
        };
      }
      return {
        status: "error",
        errorCode: "cli_nonzero_exit",
        message: `agy usage exited with code ${result.code}`,
      };
    }

    const snapshot = parseAntigravityUsageOutput(result.stdout);
    if (!snapshot) {
      if (isAuthErrorText(result.stdout)) {
        return {
          status: "auth_error",
          errorCode: "auth_rejected",
          message: "Antigravity CLI reported authentication error",
        };
      }
      return {
        status: "error",
        errorCode: "unrecognized_output",
        message: "agy usage output did not contain quota windows",
      };
    }

    return {
      status: "ok",
      snapshot,
    };
  });
}

function parseClaudeUsageWindow(raw, defaultWindowSeconds) {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const usedCandidates = [
    raw.utilization,
    raw.utilization_precise,
    raw.used_percent,
    raw.usedPercent,
    raw.used_percentage,
    raw.usedPercentage,
  ];
  let usedPercent = null;
  for (const candidate of usedCandidates) {
    if (typeof candidate === "number" && Number.isFinite(candidate)) {
      usedPercent = candidate;
      break;
    }
  }
  if (
    usedPercent === null &&
    typeof raw.remaining_percentage === "number" &&
    Number.isFinite(raw.remaining_percentage)
  ) {
    usedPercent = 100 - raw.remaining_percentage;
  }
  if (usedPercent === null) {
    return null;
  }
  const resetAt =
    parseIsoTimestamp(raw.resets_at) ??
    parseIsoTimestamp(raw.resetsAt) ??
    parseIsoTimestamp(raw.reset_at) ??
    parseIsoTimestamp(raw.resetAt);
  const windowSeconds =
    typeof raw.limit_window_seconds === "number" && raw.limit_window_seconds > 0
      ? Math.round(raw.limit_window_seconds)
      : typeof raw.window_seconds === "number" && raw.window_seconds > 0
        ? Math.round(raw.window_seconds)
        : defaultWindowSeconds;
  return usageWindowFromUsedPercent(usedPercent, resetAt, windowSeconds);
}

function normalizeClaudePlanType(raw) {
  const value = nonEmptyString(raw)?.toLowerCase();
  if (!value) {
    return null;
  }
  if (value.includes("max_20x") || value.includes("ultra")) {
    return "ultra";
  }
  if (value.includes("max")) {
    return "max";
  }
  if (value.includes("pro")) {
    return "pro";
  }
  if (value.includes("enterprise")) {
    return "enterprise";
  }
  if (value.includes("team")) {
    return "team";
  }
  if (value.includes("free")) {
    return "free";
  }
  return value.slice(0, 32);
}

function parseClaudeRateLimits(rateLimits) {
  if (!rateLimits || typeof rateLimits !== "object") {
    return null;
  }
  const fiveHour = parseClaudeUsageWindow(
    rateLimits.five_hour ?? rateLimits.fiveHour ?? rateLimits.session,
    FIVE_HOUR_SECONDS,
  );
  const weekly = parseClaudeUsageWindow(
    rateLimits.seven_day ??
      rateLimits.sevenDay ??
      rateLimits.weekly_all ??
      rateLimits.weekly,
    WEEK_SECONDS,
  );
  return fiveHour || weekly ? { fiveHour, weekly } : null;
}

export function parseClaudeUsagePayload(initResponse, usageResponse) {
  const account = initResponse?.account;
  const planType = normalizeClaudePlanType(
    usageResponse?.subscription_type ?? account?.subscriptionType,
  );
  const accountEmail = nonEmptyString(account?.email);
  const workspaceName = nonEmptyString(account?.organization);
  const subscriptionUsage = parseClaudeRateLimits(usageResponse?.rate_limits);

  if (!subscriptionUsage && !planType && !accountEmail && !workspaceName) {
    return null;
  }

  return {
    ...(accountEmail ? { accountEmail } : {}),
    ...(workspaceName ? { workspaceName } : {}),
    ...(planType ? { planType } : {}),
    ...deriveResetMetadata(subscriptionUsage),
    subscriptionUsage,
  };
}

function runNdjsonSession(command, args, env, timeoutMs, drive) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, {
      env,
      stdio: ["pipe", "pipe", "pipe"],
    });
    let stdoutBuffer = "";
    let stderrText = "";
    let settled = false;
    const waiters = [];

    const finish = (err, value) => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      killChildSafely(child);
      if (err) {
        reject(err);
      } else {
        resolve(value);
      }
    };

    const timer = setTimeout(() => {
      finish(new Error(`${command} timed out after ${timeoutMs}ms`));
    }, timeoutMs);

    const dispatchLine = (line) => {
      const trimmed = line.trim();
      if (!trimmed) {
        return;
      }
      let message;
      try {
        message = JSON.parse(trimmed);
      } catch {
        return;
      }
      for (let i = 0; i < waiters.length; i += 1) {
        const waiter = waiters[i];
        if (waiter.predicate(message)) {
          waiters.splice(i, 1);
          waiter.resolve(message);
          return;
        }
      }
    };

    child.stdout.on("data", (chunk) => {
      stdoutBuffer += chunk.toString("utf8");
      let idx = stdoutBuffer.indexOf("\n");
      while (idx !== -1) {
        const line = stdoutBuffer.slice(0, idx);
        stdoutBuffer = stdoutBuffer.slice(idx + 1);
        dispatchLine(line);
        idx = stdoutBuffer.indexOf("\n");
      }
    });

    child.stderr.on("data", (chunk) => {
      if (stderrText.length < 8192) {
        stderrText += chunk.toString("utf8");
      }
    });

    child.on("error", (err) => {
      finish(err);
    });
    child.on("close", (code) => {
      if (!settled) {
        finish(
          new Error(
            `${command} exited prematurely with code ${code ?? -1}: ${stderrText.slice(0, 300)}`,
          ),
        );
      }
    });

    const io = {
      send(message) {
        child.stdin.write(`${JSON.stringify(message)}\n`);
      },
      waitFor(predicate) {
        return new Promise((res) => {
          waiters.push({ predicate, resolve: res });
        });
      },
    };

    Promise.resolve()
      .then(() => {
        return drive(io);
      })
      .then((value) => {
        finish(null, value);
      })
      .catch((err) => {
        finish(err);
      });
  });
}

export async function probeClaudeCodeUsage({ accessToken }, options = {}) {
  const claudeBin =
    options.claudeBin ?? process.env.OKOU_PROBE_CLAUDE_BIN ?? "claude";
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;

  return await withTempHome(async (tmpHome) => {
    const env = safeBaseEnv(tmpHome, {
      CLAUDE_CODE_OAUTH_TOKEN: accessToken,
      CLAUDE_CODE_OAUTH_SCOPES: "user:inference user:profile",
      DISABLE_AUTOUPDATER: "1",
      CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
    });

    let initResponse;
    let usageResponse;
    try {
      const outcome = await runNdjsonSession(
        claudeBin,
        [
          "--print",
          "--input-format",
          "stream-json",
          "--output-format",
          "stream-json",
          "--verbose",
        ],
        env,
        timeoutMs,
        async (io) => {
          const initPromise = io.waitFor((msg) => {
            return (
              msg?.type === "control_response" &&
              msg?.response?.request_id === "probe_init"
            );
          });
          io.send({
            type: "control_request",
            request_id: "probe_init",
            request: { subtype: "initialize" },
          });
          const initMsg = await initPromise;

          const usagePromise = io.waitFor((msg) => {
            return (
              msg?.type === "control_response" &&
              msg?.response?.request_id === "probe_usage"
            );
          });
          io.send({
            type: "control_request",
            request_id: "probe_usage",
            request: { subtype: "get_usage", skip_behaviors: true },
          });
          const usageMsg = await usagePromise;
          return {
            init: initMsg?.response?.response ?? null,
            usageEnvelope: usageMsg?.response ?? null,
          };
        },
      );
      initResponse = outcome.init;
      if (outcome.usageEnvelope?.subtype === "error") {
        const message =
          nonEmptyString(outcome.usageEnvelope.error) ?? "get_usage failed";
        return {
          status: isAuthErrorText(message) ? "auth_error" : "error",
          errorCode: isAuthErrorText(message)
            ? "auth_rejected"
            : "claude_usage_error",
          message,
        };
      }
      usageResponse = outcome.usageEnvelope?.response ?? null;
    } catch (error) {
      const message =
        error instanceof Error ? error.message : "claude execution failed";
      return {
        status: isAuthErrorText(message) ? "auth_error" : "error",
        errorCode: isAuthErrorText(message)
          ? "auth_rejected"
          : "cli_exec_failed",
        message,
      };
    }

    const snapshot = parseClaudeUsagePayload(initResponse, usageResponse);
    if (!snapshot || !snapshot.subscriptionUsage) {
      return {
        status: "error",
        errorCode: "usage_unavailable",
        message: "Claude CLI did not return rate limits",
      };
    }

    return {
      status: "ok",
      snapshot,
    };
  });
}

function parseCodexRateLimitWindow(raw, defaultSeconds) {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const usedPercent = raw.usedPercent;
  if (typeof usedPercent !== "number" || !Number.isFinite(usedPercent)) {
    return null;
  }
  const windowSeconds =
    typeof raw.windowDurationMins === "number" && raw.windowDurationMins > 0
      ? Math.round(raw.windowDurationMins * 60)
      : defaultSeconds;
  const resetAt = parseIsoTimestamp(raw.resetsAt);
  return usageWindowFromUsedPercent(usedPercent, resetAt, windowSeconds);
}

function parseCodexCredits(raw) {
  if (!raw || typeof raw !== "object") {
    return null;
  }
  if (typeof raw.unlimited !== "boolean") {
    return null;
  }
  if (raw.unlimited) {
    return { unlimited: true, balance: null };
  }
  const balanceText = nonEmptyString(raw.balance);
  if (balanceText !== null && /^\d+(?:\.\d+)?$/u.test(balanceText)) {
    const num = Number(balanceText);
    if (Number.isFinite(num) && num >= 0) {
      return { unlimited: false, balance: num };
    }
  }
  return { unlimited: false, balance: null };
}

function earliestFutureResetCreditExpiry(summary) {
  const credits = summary?.credits;
  if (!Array.isArray(credits)) {
    return null;
  }
  const nowMs = Date.now();
  let earliestMs = null;
  for (const credit of credits) {
    if (credit?.status && credit.status !== "available") {
      continue;
    }
    const iso = parseIsoTimestamp(credit?.expiresAt);
    if (!iso) {
      continue;
    }
    const ms = Date.parse(iso);
    if (ms > nowMs && (earliestMs === null || ms < earliestMs)) {
      earliestMs = ms;
    }
  }
  return earliestMs === null ? null : new Date(earliestMs).toISOString();
}

function classifyCodexWindows(bucket) {
  const primary = parseCodexRateLimitWindow(bucket.primary, FIVE_HOUR_SECONDS);
  const secondary = parseCodexRateLimitWindow(bucket.secondary, WEEK_SECONDS);
  let fiveHour = null;
  let weekly = null;
  for (const win of [primary, secondary].filter(Boolean)) {
    if (win.windowSeconds >= DAY_SECONDS * 2) {
      weekly = weekly ?? win;
    } else if (!fiveHour) {
      fiveHour = win;
    } else if (!weekly) {
      weekly = win;
    }
  }
  return fiveHour || weekly ? { fiveHour, weekly } : null;
}

function parseCodexResetCreditCount(summary) {
  const availableCount = summary?.availableCount;
  if (
    typeof availableCount === "number" &&
    Number.isInteger(availableCount) &&
    availableCount >= 0
  ) {
    return availableCount;
  }
  return null;
}

export function parseCodexRateLimitsResult(result, idToken) {
  const bucket = result?.rateLimits;
  if (!bucket || typeof bucket !== "object") {
    return null;
  }
  const subscriptionUsage = classifyCodexWindows(bucket);
  const rawPlan = nonEmptyString(bucket.planType);
  const planType = rawPlan && rawPlan !== "unknown" ? rawPlan : null;
  const subscriptionCredits = parseCodexCredits(bucket.credits);
  const subscriptionResetCredits = parseCodexResetCreditCount(
    result?.rateLimitResetCredits,
  );
  const subscriptionResetCreditsNextExpiresAt = earliestFutureResetCreditExpiry(
    result?.rateLimitResetCredits,
  );
  const accountEmail = extractEmailFromIdToken(idToken);

  return {
    ...(accountEmail ? { accountEmail } : {}),
    ...(planType ? { planType } : {}),
    ...deriveResetMetadata(subscriptionUsage),
    subscriptionUsage,
    ...(subscriptionCredits ? { subscriptionCredits } : {}),
    subscriptionResetCredits,
    subscriptionResetCreditsNextExpiresAt,
  };
}

async function runCodexAppServerRpc(
  { accessToken, accountId, idToken },
  options,
  runCalls,
) {
  const codexBin =
    options.codexBin ?? process.env.OKOU_PROBE_CODEX_BIN ?? "codex";
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;

  return await withTempHome(async (tmpHome) => {
    const codexHome = join(tmpHome, ".codex");
    await mkdir(codexHome, { recursive: true, mode: 0o700 });
    await chmod(codexHome, 0o700);

    const authPayload = {
      auth_mode: "chatgpt",
      OPENAI_API_KEY: null,
      tokens: {
        id_token:
          nonEmptyString(idToken) ?? buildPlaceholderCodexIdToken(accountId),
        access_token: accessToken,
        refresh_token: "okou-codex-local-refresh-placeholder",
        account_id: accountId,
      },
      last_refresh: new Date().toISOString(),
    };
    await writeFile(join(codexHome, "auth.json"), JSON.stringify(authPayload), {
      mode: 0o600,
    });

    const env = safeBaseEnv(tmpHome, {
      CODEX_HOME: codexHome,
      CODEX_REFRESH_TOKEN_URL_OVERRIDE: CODEX_REFRESH_NOOP_URL,
    });

    return await runNdjsonSession(
      codexBin,
      ["app-server", "--stdio"],
      env,
      timeoutMs,
      async (io) => {
        const initPromise = io.waitFor((msg) => {
          return msg?.id === 1;
        });
        io.send({
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {
            clientInfo: {
              name: "okou-subscription-probe",
              version: "1.0.0",
            },
          },
        });
        const initRes = await initPromise;
        if (initRes?.error) {
          throw new Error(
            initRes.error.message ?? "codex app-server initialize failed",
          );
        }
        io.send({ jsonrpc: "2.0", method: "initialized" });
        return await runCalls(io);
      },
    );
  });
}

export async function probeCodexUsage(credentials, options = {}) {
  try {
    const res = await runCodexAppServerRpc(credentials, options, async (io) => {
      const readPromise = io.waitFor((msg) => {
        return msg?.id === 2;
      });
      io.send({
        jsonrpc: "2.0",
        id: 2,
        method: "account/rateLimits/read",
        params: {},
      });
      return await readPromise;
    });

    if (res?.error) {
      const message =
        nonEmptyString(res.error.message) ?? "codex rateLimits/read failed";
      return {
        status: isAuthErrorText(message) ? "auth_error" : "error",
        errorCode: isAuthErrorText(message)
          ? "auth_rejected"
          : "codex_rpc_error",
        message,
      };
    }

    const snapshot = parseCodexRateLimitsResult(
      res?.result,
      credentials.idToken,
    );
    if (!snapshot) {
      return {
        status: "error",
        errorCode: "unrecognized_output",
        message: "codex app-server returned empty rate limits",
      };
    }

    return {
      status: "ok",
      snapshot,
    };
  } catch (error) {
    const message =
      error instanceof Error ? error.message : "codex execution failed";
    return {
      status: isAuthErrorText(message) ? "auth_error" : "error",
      errorCode: isAuthErrorText(message) ? "auth_rejected" : "cli_exec_failed",
      message,
    };
  }
}

const VALID_CODEX_CONSUME_OUTCOMES = new Set([
  "reset",
  "nothingToReset",
  "noCredit",
  "alreadyRedeemed",
]);

export async function consumeCodexResetCredit(
  { accessToken, accountId, idToken, idempotencyKey },
  options = {},
) {
  try {
    const { consumeRes, readRes } = await runCodexAppServerRpc(
      { accessToken, accountId, idToken },
      options,
      async (io) => {
        const consumePromise = io.waitFor((msg) => {
          return msg?.id === 2;
        });
        io.send({
          jsonrpc: "2.0",
          id: 2,
          method: "account/rateLimitResetCredit/consume",
          params: { idempotencyKey },
        });
        const consume = await consumePromise;
        if (consume?.error) {
          return { consumeRes: consume, readRes: null };
        }
        const readPromise = io.waitFor((msg) => {
          return msg?.id === 3;
        });
        io.send({
          jsonrpc: "2.0",
          id: 3,
          method: "account/rateLimits/read",
          params: {},
        });
        const read = await readPromise;
        return { consumeRes: consume, readRes: read };
      },
    );

    if (consumeRes?.error) {
      const message =
        nonEmptyString(consumeRes.error.message) ??
        "codex reset credit consume failed";
      return {
        status: isAuthErrorText(message) ? "auth_error" : "error",
        errorCode: isAuthErrorText(message)
          ? "auth_rejected"
          : "codex_rpc_error",
        message,
      };
    }

    const outcome = consumeRes?.result?.outcome;
    if (!VALID_CODEX_CONSUME_OUTCOMES.has(outcome)) {
      return {
        status: "error",
        errorCode: "unrecognized_output",
        message: "codex reset credit consume returned unknown outcome",
      };
    }

    const snapshot =
      readRes && !readRes.error
        ? parseCodexRateLimitsResult(readRes.result, idToken)
        : null;

    return {
      status: "ok",
      outcome,
      snapshot,
    };
  } catch (error) {
    const message =
      error instanceof Error ? error.message : "codex execution failed";
    return {
      status: isAuthErrorText(message) ? "auth_error" : "error",
      errorCode: isAuthErrorText(message) ? "auth_rejected" : "cli_exec_failed",
      message,
    };
  }
}

export async function runProbeUsage(request, options = {}) {
  switch (request.provider) {
    case "antigravity":
      return await probeAntigravityUsage(request, options);
    case "claude-code-oauth-token":
      return await probeClaudeCodeUsage(request, options);
    case "codex-oauth-token":
      return await probeCodexUsage(request, options);
    default:
      return {
        status: "error",
        errorCode: "unsupported_provider",
        message: "Unsupported subscription provider",
      };
  }
}
