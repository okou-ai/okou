import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { test } from "node:test";

import {
  captureAntigravityInference,
  CLI_PREREQUISITE_RESPONSES,
  DUMMY_AGY_ACCESS_TOKEN,
  PARITY_STATIC_RESPONSES,
} from "./subscription-usage-cli-capture.mjs";

const model = "gemini-4-neon";
const answer = "fixture-response-ok";
const cloudCode = "daily-cloudcode-pa.googleapis.com";
const availableModels = {
  defaultAgentModelId: model,
  agentModelSorts: [
    { displayName: "Recommended", groups: [{ modelIds: [model] }] },
  ],
  models: {
    [model]: {
      displayName: "Gemini 4 Neon",
      model: "MODEL_GOOGLE_GEMINI_2_5_PRO",
      maxOutputTokens: 8192,
      apiProvider: "API_PROVIDER_GOOGLE_GEMINI",
      modelId: model,
      modelFamily: model,
      maxTokens: 1_048_576,
      quotaInfo: { remainingFraction: 0.93 },
    },
  },
};

const inferencePath = "/v1internal:streamGenerateContent";
const cloudCodePost = `POST https://${cloudCode}/v1internal:`;
const quotaPath = "/v1internal:retrieveUserQuotaSummary";
const quota = `POST https://${cloudCode}${quotaPath}`;
const startupResponses = new Map([
  ...CLI_PREREQUISITE_RESPONSES,
  ...Array.from(PARITY_STATIC_RESPONSES).filter(([key]) => {
    return key.startsWith(cloudCodePost);
  }),
  [`${cloudCodePost}fetchAvailableModels`, availableModels],
  [`${cloudCodePost}listExperiments`, { experiments: [] }],
  [`${cloudCodePost}fetchAdminControls`, {}],
]);
const emptyUnavailable = {
  status: 503,
  contentType: "text/plain",
  rawBody: "",
};

const reconnect = {
  status: 424,
  body: {
    error: "TOKEN_REFRESH_FAILED",
    connectors: ["antigravity"],
    failureReason: "reconnect_required",
  },
};

async function prompt(
  signal,
  firstResponse,
  { redirect, startup = startupResponses } = {},
) {
  const attempts = [];
  const redirected = new Set();
  function respond({ method, host, pathname, rawBody }) {
    const key = `${method} https://${host}${pathname}`;
    if (key !== `POST https://${cloudCode}${inferencePath}`) {
      const body = startup.get(key);
      if (body === undefined) {
        return;
      }
      const location = redirect?.(pathname);
      if (location && !redirected.has(key)) {
        redirected.add(key);
        return {
          status: 307,
          headers: { location },
          contentType: "text/plain",
          rawBody: "",
        };
      }
      return { status: 200, body };
    }
    const request = JSON.parse(rawBody);
    // AGY can also run a checkpoint in the background on this endpoint.
    if (request.requestType === "agent") {
      attempts.push(request);
      if (attempts.length === 1) {
        return firstResponse;
      }
    }
    const response = {
      candidates: [
        {
          content: { role: "model", parts: [{ text: answer }] },
          finishReason: "STOP",
        },
      ],
    };
    return {
      status: 200,
      contentType: "text/event-stream",
      rawBody: `data: ${JSON.stringify({ response })}\n\n`,
    };
  }
  const result = await captureAntigravityInference(
    signal,
    respond,
    model,
    "Respond OK without tools." + " q".repeat(34_000),
  );
  for (const request of result.requests) {
    assert.notEqual(request.host, "oauth2.googleapis.com");
    if (request.host === cloudCode && request.pathname === inferencePath) {
      assert.equal(
        request.headers.authorization,
        `Bearer ${DUMMY_AGY_ACCESS_TOKEN}`,
      );
    }
  }
  return { ...result, attempts };
}

test(
  "AGY resends redirected requests and retries inference on an empty 503",
  { timeout: 30_000 },
  async ({ signal }) => {
    const result = await prompt(signal, emptyUnavailable, {
      redirect(pathname) {
        return pathname;
      },
    });
    // AGY needs both answers at startup: it has no model without the first and
    // ignores the tool policy without the second.
    for (const path of [
      "/v1internal:loadCodeAssist",
      "/v1internal:listExperiments",
    ]) {
      const [redirected, resent] = result.requests.filter(({ pathname }) => {
        return pathname === path;
      });
      assert.ok(redirected && resent, `${path} was not resent`);
      assert.equal(resent.method, "POST");
      assert.equal(resent.url, redirected.url);
      assert.equal(resent.rawBody, redirected.rawBody);
      assert.equal(
        resent.headers.authorization,
        redirected.headers.authorization,
      );
    }
    assert.equal(result.answer.trim(), answer);
    assert.equal(result.stopReason, "end_turn");
    assert.equal(result.attempts.length, 2);
    const [first, second] = result.attempts;
    assert.ok(Buffer.byteLength(JSON.stringify(first)) > 64 * 1024);
    assert.ok(first.requestId && second.requestId);
    assert.notEqual(first.requestId, second.requestId);
    assert.deepEqual(first.request.contents, second.request.contents);
  },
);

test(
  "AGY stops on a confirmed reconnect instead of retrying inference",
  { timeout: 30_000 },
  async ({ signal }) => {
    const result = await prompt(signal, reconnect);
    assert.equal(result.attempts.length, 1);
    assert.match(result.answer, /request failed \(code 424\)/i);
  },
);

test(
  "AGY capture fails when the CLI ignores an unhandled background request",
  { timeout: 30_000 },
  async ({ signal }) => {
    const startup = new Map(startupResponses);
    startup.delete(quota);
    await assert.rejects(prompt(signal, reconnect, { startup }), {
      message: `Unhandled CLI requests: ${quota}`,
    });
  },
);

const doubleSlashQuota = `https://${cloudCode}//extra${quotaPath}`;
for (const [target, expected] of [
  [doubleSlashQuota, `POST ${doubleSlashQuota}`],
  ["http://quota.invalid/summary", "POST http://quota.invalid/summary"],
  ["https://quota.invalid/summary", "CONNECT quota.invalid:443"],
]) {
  test(
    `AGY capture fails on an unhandled background redirect to ${target}`,
    { timeout: 30_000 },
    async ({ signal }) => {
      await assert.rejects(
        prompt(signal, reconnect, {
          redirect(pathname) {
            if (pathname === quotaPath) {
              return `${target}?ignored=1`;
            }
          },
        }),
        { message: `Unhandled CLI requests: ${expected}` },
      );
    },
  );
}

test(
  "AGY capture reports a model selection failure alongside a missing fixture",
  { timeout: 30_000 },
  async ({ signal }) => {
    const startup = new Map(startupResponses);
    startup.delete(quota);
    startup.set(`${cloudCodePost}fetchAvailableModels`, { models: {} });
    await assert.rejects(prompt(signal, reconnect, { startup }), (error) => {
      assert.ok(error instanceof AggregateError);
      const [rpc, missing] = error.errors;
      assert.match(rpc.message, /session\/set_config_option/);
      assert.equal(missing.message, `Unhandled CLI requests: ${quota}`);
      return true;
    });
  },
);
