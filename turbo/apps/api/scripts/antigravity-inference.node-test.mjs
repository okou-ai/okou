import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { test } from "node:test";

import {
  captureAntigravityInference,
  DUMMY_AGY_ACCESS_TOKEN,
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
const emptyUnavailable = {
  status: 503,
  contentType: "text/plain",
  rawBody: "",
};

async function prompt(signal, firstResponse, redirectFirst = false) {
  const attempts = [];
  const redirected = new Set();
  function respond({ host, pathname, rawBody }) {
    if (
      redirectFirst &&
      pathname !== inferencePath &&
      !redirected.has(host + pathname)
    ) {
      redirected.add(host + pathname);
      return {
        status: 307,
        headers: { location: pathname },
        contentType: "text/plain",
        rawBody: "",
      };
    }
    if (host !== cloudCode) {
      return;
    }
    if (pathname === "/v1internal:fetchAvailableModels") {
      return { status: 200, body: availableModels };
    }
    if (pathname === "/v1internal:listExperiments") {
      return { status: 200, body: { experiments: [] } };
    }
    if (pathname === "/v1internal:fetchAdminControls") {
      return { status: 200, body: {} };
    }
    if (pathname !== inferencePath) {
      return;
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
    const result = await prompt(signal, emptyUnavailable, true);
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
    const result = await prompt(signal, {
      status: 424,
      body: {
        error: "TOKEN_REFRESH_FAILED",
        connectors: ["antigravity"],
        failureReason: "reconnect_required",
      },
    });
    assert.equal(result.attempts.length, 1);
    assert.match(result.answer, /request failed \(code 424\)/i);
  },
);
