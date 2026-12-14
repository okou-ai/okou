"use strict";

const crypto = require("node:crypto");
const fs = require("node:fs");
const fsp = require("node:fs/promises");
const http = require("node:http");
const https = require("node:https");

const EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
const MAX_MANIFEST_BYTES = 65536;
const DEFAULT_METADATA_TIMEOUT_MS = 30_000;
const DEFAULT_TRANSFER_TIMEOUT_MS = 180_000;

function encodeRfc3986(segment) {
  return encodeURIComponent(segment).replace(/[!'()*]/g, (ch) => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`);
}

function encodeS3Path(bucket, key) {
  const encodedBucket = encodeRfc3986(bucket);
  const encodedKey = key
    .split("/")
    .map((segment) => encodeRfc3986(segment))
    .join("/");
  return `/${encodedBucket}/${encodedKey}`;
}

function hmacSha256(key, data) {
  return crypto.createHmac("sha256", key).update(data).digest();
}

function sha256Hex(data) {
  return crypto.createHash("sha256").update(data).digest("hex");
}

function formatAmzDate(date) {
  const iso = date.toISOString();
  const amzDate = iso.replace(/[:-]|\.\d{3}/g, "");
  return { amzDate, dateStamp: amzDate.slice(0, 8) };
}

function signS3Request({
  method,
  url,
  headers = {},
  payloadSha256 = EMPTY_SHA256,
  accessKeyId,
  secretAccessKey,
  region = "auto",
  service = "s3",
  now = new Date(),
}) {
  const parsed = new URL(url);
  const { amzDate, dateStamp } = formatAmzDate(now);
  const canonicalHeadersMap = Object.create(null);

  for (const [rawKey, rawVal] of Object.entries(headers)) {
    if (rawVal === undefined || rawVal === null) {
      continue;
    }
    const key = rawKey.toLowerCase().trim();
    const val = String(rawVal).trim().replace(/\s+/g, " ");
    canonicalHeadersMap[key] = val;
  }
  canonicalHeadersMap.host = parsed.host;
  canonicalHeadersMap["x-amz-content-sha256"] = payloadSha256;
  canonicalHeadersMap["x-amz-date"] = amzDate;

  const sortedHeaderKeys = Object.keys(canonicalHeadersMap).sort();
  const canonicalHeaders = sortedHeaderKeys.map((k) => `${k}:${canonicalHeadersMap[k]}\n`).join("");
  const signedHeaders = sortedHeaderKeys.join(";");

  const canonicalQuery = [...parsed.searchParams.entries()]
    .map(([k, v]) => [encodeRfc3986(k), encodeRfc3986(v)])
    .sort((a, b) => (a[0] === b[0] ? (a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0) : a[0] < b[0] ? -1 : 1))
    .map(([k, v]) => `${k}=${v}`)
    .join("&");

  const canonicalRequest = [
    method.toUpperCase(),
    parsed.pathname,
    canonicalQuery,
    canonicalHeaders,
    signedHeaders,
    payloadSha256,
  ].join("\n");

  const credentialScope = `${dateStamp}/${region}/${service}/aws4_request`;
  const stringToSign = [
    "AWS4-HMAC-SHA256",
    amzDate,
    credentialScope,
    sha256Hex(canonicalRequest),
  ].join("\n");

  const kDate = hmacSha256(`AWS4${secretAccessKey}`, dateStamp);
  const kRegion = hmacSha256(kDate, region);
  const kService = hmacSha256(kRegion, service);
  const kSigning = hmacSha256(kService, "aws4_request");
  const signature = crypto.createHmac("sha256", kSigning).update(stringToSign).digest("hex");

  const outHeaders = { ...headers };
  outHeaders.host = parsed.host;
  outHeaders["x-amz-date"] = amzDate;
  outHeaders["x-amz-content-sha256"] = payloadSha256;
  outHeaders.authorization = `AWS4-HMAC-SHA256 Credential=${accessKeyId}/${credentialScope}, SignedHeaders=${signedHeaders}, Signature=${signature}`;
  return outHeaders;
}

class R2Error extends Error {
  constructor(message, { statusCode = 0, code = "", retryable = false } = {}) {
    super(message);
    this.name = "R2Error";
    this.statusCode = statusCode;
    this.code = code;
    this.retryable = retryable;
  }
}

function parseS3ErrorCode(bodyText) {
  const match = String(bodyText || "").match(/<Code>([^<]+)<\/Code>/);
  return match ? match[1] : "";
}

function isRetryableStatus(statusCode) {
  return statusCode === 429 || statusCode === 500 || statusCode === 502 || statusCode === 503 || statusCode === 504;
}

function isLoopbackHost(hostname) {
  return hostname === "127.0.0.1" || hostname === "localhost" || hostname === "::1" || hostname === "[::1]";
}

function drainResponse(res) {
  res.on("error", () => {});
  res.resume();
}

function stripTrailingSlashes(str) {
  let end = str.length;
  while (end > 0 && str.charCodeAt(end - 1) === 0x2f) {
    end -= 1;
  }
  return end === str.length ? str : str.slice(0, end);
}

function requestRaw({ method, url, headers, body, timeoutMs }) {
  const parsed = new URL(url);
  if (parsed.protocol !== "https:" && !(parsed.protocol === "http:" && isLoopbackHost(parsed.hostname))) {
    return Promise.reject(new R2Error(`Unsupported R2 endpoint protocol: ${parsed.protocol}`, { retryable: false }));
  }
  const transport = parsed.protocol === "http:" ? http : https;

  const cleanupBody = () => {
    if (body && typeof body.destroy === "function" && !body.destroyed) {
      body.destroy();
    }
  };

  return new Promise((resolve, reject) => {
    let timer;
    const clearRequestTimer = () => {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
    };

    const req = transport.request(
      parsed,
      {
        method,
        headers,
      },
      (res) => {
        clearRequestTimer();
        if ((res.statusCode || 0) >= 300) {
          cleanupBody();
        }
        resolve(res);
      },
    );

    timer = setTimeout(() => {
      cleanupBody();
      req.destroy(new R2Error(`R2 ${method} request timed out after ${timeoutMs}ms`, { retryable: true }));
    }, timeoutMs);

    req.on("close", () => {
      clearRequestTimer();
      cleanupBody();
    });
    req.on("error", (err) => {
      clearRequestTimer();
      cleanupBody();
      if (err instanceof R2Error) {
        reject(err);
      } else {
        reject(new R2Error(`R2 ${method} network error: ${err.code || err.message}`, { retryable: true }));
      }
    });

    if (body && typeof body.pipe === "function") {
      body.on("error", (err) => {
        req.destroy(new R2Error(`R2 ${method} stream error: ${err.message}`, { retryable: false }));
      });
      body.pipe(req);
    } else if (body !== undefined && body !== null) {
      req.end(body);
    } else {
      req.end();
    }
  });
}

function readBoundedResponse(res, maxBytes, timeoutMs = DEFAULT_METADATA_TIMEOUT_MS) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;

    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      res.destroy();
      reject(new R2Error(`R2 response body timed out after ${timeoutMs}ms`, { retryable: true }));
    }, timeoutMs);

    const finish = (buf) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(buf);
    };

    const fail = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      res.destroy();
      reject(err);
    };

    res.on("data", (chunk) => {
      if (settled) {
        return;
      }
      total += chunk.length;
      if (total > maxBytes) {
        fail(new R2Error(`R2 response exceeded maximum limit (${maxBytes} bytes)`, { statusCode: res.statusCode || 0 }));
        return;
      }
      chunks.push(chunk);
    });
    res.on("end", () => {
      finish(Buffer.concat(chunks));
    });
    res.on("close", () => {
      if (!settled && !res.complete) {
        fail(new R2Error("R2 response stream closed prematurely", { retryable: true }));
      }
    });
    res.on("error", (err) => {
      fail(new R2Error(`R2 response read error: ${err.code || err.message}`, { retryable: true }));
    });
  });
}

async function withOneRetry(fn) {
  try {
    return await fn();
  } catch (err) {
    if (err instanceof R2Error && err.retryable) {
      return await fn();
    }
    throw err;
  }
}

class R2Client {
  constructor({
    endpointUrl,
    bucketName,
    accessKeyId,
    secretAccessKey,
    region = "auto",
    metadataTimeoutMs = DEFAULT_METADATA_TIMEOUT_MS,
    transferTimeoutMs = DEFAULT_TRANSFER_TIMEOUT_MS,
  }) {
    this.endpointUrl = stripTrailingSlashes(endpointUrl);
    this.bucketName = bucketName;
    this.accessKeyId = accessKeyId;
    this.secretAccessKey = secretAccessKey;
    this.region = region;
    this.metadataTimeoutMs = metadataTimeoutMs;
    this.transferTimeoutMs = transferTimeoutMs;
  }

  objectUrl(key) {
    return `${this.endpointUrl}${encodeS3Path(this.bucketName, key)}`;
  }

  signedHeaders(method, url, extraHeaders = {}, payloadSha256 = EMPTY_SHA256) {
    return signS3Request({
      method,
      url,
      headers: extraHeaders,
      payloadSha256,
      accessKeyId: this.accessKeyId,
      secretAccessKey: this.secretAccessKey,
      region: this.region,
    });
  }

  async getManifest(key) {
    const url = this.objectUrl(key);
    return withOneRetry(async () => {
      const headers = this.signedHeaders("GET", url, { range: `bytes=0-${MAX_MANIFEST_BYTES}` });
      const res = await requestRaw({ method: "GET", url, headers, timeoutMs: this.metadataTimeoutMs });
      const status = res.statusCode || 0;
      if (status === 404) {
        drainResponse(res);
        return { found: false };
      }
      if (status === 200 || status === 206) {
        const body = await readBoundedResponse(res, MAX_MANIFEST_BYTES, this.metadataTimeoutMs);
        const etag = typeof res.headers.etag === "string" ? res.headers.etag.trim() : "";
        return { found: true, body, etag };
      }
      const errBody = await readBoundedResponse(res, 4096, this.metadataTimeoutMs).catch(() => Buffer.alloc(0));
      const code = parseS3ErrorCode(errBody.toString("utf8"));
      if (code === "NoSuchKey") {
        return { found: false };
      }
      throw new R2Error(`R2 GET manifest failed (HTTP ${status}${code ? ` ${code}` : ""})`, {
        statusCode: status,
        code,
        retryable: isRetryableStatus(status),
      });
    });
  }

  async headObject(key) {
    const url = this.objectUrl(key);
    return withOneRetry(async () => {
      const headers = this.signedHeaders("HEAD", url);
      const res = await requestRaw({ method: "HEAD", url, headers, timeoutMs: this.metadataTimeoutMs });
      const status = res.statusCode || 0;
      drainResponse(res);
      if (status === 404) {
        return { found: false };
      }
      if (status === 200) {
        const len = Number.parseInt(String(res.headers["content-length"] || ""), 10);
        const etag = typeof res.headers.etag === "string" ? res.headers.etag.trim() : "";
        return {
          found: true,
          contentLength: Number.isFinite(len) ? len : null,
          etag,
        };
      }
      throw new R2Error(`R2 HEAD failed (HTTP ${status})`, {
        statusCode: status,
        retryable: isRetryableStatus(status),
      });
    });
  }

  async downloadObject(key, destPath, expectedSize) {
    const url = this.objectUrl(key);
    return withOneRetry(async () => {
      // Request one extra byte so an oversized object is caught before filling the runner disk.
      const headers = this.signedHeaders("GET", url, { range: `bytes=0-${expectedSize}` });
      const res = await requestRaw({ method: "GET", url, headers, timeoutMs: this.transferTimeoutMs });
      const status = res.statusCode || 0;
      if (status === 404) {
        drainResponse(res);
        return { found: false };
      }
      if (status !== 200 && status !== 206) {
        const errBody = await readBoundedResponse(res, 4096, this.metadataTimeoutMs).catch(() => Buffer.alloc(0));
        const code = parseS3ErrorCode(errBody.toString("utf8"));
        if (code === "NoSuchKey") {
          return { found: false };
        }
        throw new R2Error(`R2 GET payload failed (HTTP ${status}${code ? ` ${code}` : ""})`, {
          statusCode: status,
          code,
          retryable: isRetryableStatus(status),
        });
      }

      const hash = crypto.createHash("sha256");
      let sizeBytes = 0;
      const out = fs.createWriteStream(destPath);

      try {
        await new Promise((resolve, reject) => {
          let settled = false;
          let timer;

          const fail = (err) => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            res.destroy();
            out.destroy();
            reject(err);
          };

          timer = setTimeout(() => {
            fail(
              new R2Error(`R2 payload download timed out after ${this.transferTimeoutMs}ms`, {
                statusCode: status,
                retryable: true,
              }),
            );
          }, this.transferTimeoutMs);

          res.on("data", (chunk) => {
            if (settled) return;
            sizeBytes += chunk.length;
            if (sizeBytes > expectedSize) {
              fail(
                new R2Error(
                  `R2 payload exceeded expected size (${expectedSize} bytes)`,
                  { statusCode: status, retryable: false },
                ),
              );
              return;
            }
            hash.update(chunk);
            if (!out.write(chunk)) {
              res.pause();
            }
          });
          out.on("drain", () => {
            if (!settled) {
              res.resume();
            }
          });
          res.on("end", () => {
            if (!settled) {
              out.end();
            }
          });
          res.on("close", () => {
            if (!settled && !res.complete) {
              fail(new R2Error("R2 payload stream closed prematurely", { statusCode: status, retryable: true }));
            }
          });
          res.on("error", (err) => fail(new R2Error(`R2 payload stream error: ${err.code || err.message}`, { retryable: true })));
          out.on("error", (err) => fail(new R2Error(`Local file write error: ${err.message}`, { retryable: false })));
          out.on("finish", () => {
            if (!settled) {
              settled = true;
              clearTimeout(timer);
              resolve();
            }
          });
        });
      } catch (err) {
        await fsp.rm(destPath, { force: true });
        throw err;
      }

      return {
        found: true,
        sizeBytes,
        sha256: hash.digest("hex"),
      };
    });
  }

  async putManifest(key, jsonBuffer, { ifMatch, ifNoneMatch } = {}) {
    const url = this.objectUrl(key);
    const payloadSha256 = sha256Hex(jsonBuffer);
    const extra = {
      "content-type": "application/json",
      "cache-control": "private, no-store",
      "content-length": String(jsonBuffer.length),
    };
    if (ifMatch) {
      extra["if-match"] = ifMatch;
    } else if (ifNoneMatch) {
      extra["if-none-match"] = ifNoneMatch;
    }
    const headers = this.signedHeaders("PUT", url, extra, payloadSha256);
    const res = await requestRaw({
      method: "PUT",
      url,
      headers,
      body: jsonBuffer,
      timeoutMs: this.metadataTimeoutMs,
    });
    const status = res.statusCode || 0;
    const errBody = await readBoundedResponse(res, 4096, this.metadataTimeoutMs).catch(() => Buffer.alloc(0));
    const code = parseS3ErrorCode(errBody.toString("utf8"));
    if (status >= 200 && status < 300) {
      return {
        status: "ok",
        etag: typeof res.headers.etag === "string" ? res.headers.etag.trim() : "",
      };
    }
    if (status === 412 || code === "PreconditionFailed" || code === "ConditionalRequestConflict") {
      return { status: "precondition-failed" };
    }
    throw new R2Error(`R2 PUT manifest failed (HTTP ${status}${code ? ` ${code}` : ""})`, {
      statusCode: status,
      code,
      retryable: false,
    });
  }

  async putObjectFile(key, filePath, { sizeBytes, sha256, contentType, ifNoneMatch = "*" }) {
    const url = this.objectUrl(key);
    const extra = {
      "content-type": contentType,
      "cache-control": "private, no-store",
      "content-length": String(sizeBytes),
    };
    if (ifNoneMatch) {
      extra["if-none-match"] = ifNoneMatch;
    }
    const headers = this.signedHeaders("PUT", url, extra, sha256);
    const stream = fs.createReadStream(filePath);
    const res = await requestRaw({
      method: "PUT",
      url,
      headers,
      body: stream,
      timeoutMs: this.transferTimeoutMs,
    });
    const status = res.statusCode || 0;
    const errBody = await readBoundedResponse(res, 4096, this.metadataTimeoutMs).catch(() => Buffer.alloc(0));
    const code = parseS3ErrorCode(errBody.toString("utf8"));
    if (status >= 200 && status < 300) {
      return { status: "ok" };
    }
    if (status === 412 || code === "PreconditionFailed" || code === "ConditionalRequestConflict") {
      return { status: "precondition-failed" };
    }
    throw new R2Error(`R2 PUT payload failed (HTTP ${status}${code ? ` ${code}` : ""})`, {
      statusCode: status,
      code,
      retryable: false,
    });
  }

  async deleteObject(key) {
    const url = this.objectUrl(key);
    return withOneRetry(async () => {
      const headers = this.signedHeaders("DELETE", url);
      const res = await requestRaw({ method: "DELETE", url, headers, timeoutMs: this.metadataTimeoutMs });
      const status = res.statusCode || 0;
      drainResponse(res);
      if (status === 200 || status === 204 || status === 404) {
        return;
      }
      throw new R2Error(`R2 DELETE failed (HTTP ${status})`, {
        statusCode: status,
        retryable: isRetryableStatus(status),
      });
    });
  }
}

module.exports = {
  EMPTY_SHA256,
  MAX_MANIFEST_BYTES,
  encodeS3Path,
  signS3Request,
  R2Error,
  R2Client,
};
