import { createPrivateKey, sign } from "node:crypto";
import { appendFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const origin = "https://api.appstoreconnect.apple.com";
const bundleId = "ai.okou.ios";

// The injected origin is only used by the loopback integration tests. The CLI
// always uses Apple's canonical origin, including when following pagination.
export class AppStoreConnect {
  constructor({ keyId, issuerId, privateKey, apiOrigin = origin }) {
    this.keyId = keyId;
    this.issuerId = issuerId;
    this.privateKey = createPrivateKey(privateKey);
    this.origin = apiOrigin;
  }

  async request(path, { method = "GET", body } = {}) {
    const url = new URL(path, this.origin);
    if (url.origin !== this.origin)
      throw new Error("Unexpected Apple API pagination origin");
    const now = Math.floor(Date.now() / 1000);
    const encode = (value) =>
      Buffer.from(JSON.stringify(value)).toString("base64url");
    const payload = `${encode({ alg: "ES256", kid: this.keyId, typ: "JWT" })}.${encode({ iss: this.issuerId, iat: now - 10, exp: now + 600, aud: "appstoreconnect-v1" })}`;
    const signature = sign("sha256", Buffer.from(payload), {
      key: this.privateKey,
      dsaEncoding: "ieee-p1363",
    }).toString("base64url");
    const response = await fetch(url, {
      method,
      headers: {
        Authorization: `Bearer ${payload}.${signature}`,
        "Content-Type": "application/json",
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      signal: AbortSignal.timeout(30_000),
    });
    if (!response.ok) {
      // Apple's free-text details and metadata can contain private account data.
      // Report structured codes and field names, including nested review errors.
      const { errors } = (await response.json().catch(() => null)) ?? {};
      const reasons = new Set();
      for (const error of Array.isArray(errors) ? errors : []) {
        const related = Object.values(
          error?.meta?.associatedErrors ?? {},
        ).flat();
        for (const item of [error, ...related]) {
          if (!/^[A-Z][A-Z0-9_.]{0,100}$/u.test(item?.code ?? "")) continue;
          const field = item.source?.pointer;
          reasons.add(
            typeof field === "string" &&
              /^\/data\/(attributes|relationships)(\/[A-Za-z][A-Za-z0-9]*){1,4}$/u.test(
                field,
              )
              ? `${item.code} at ${field}`
              : item.code,
          );
        }
      }
      const details = [...reasons].slice(0, 8).join(", ");
      throw Object.assign(
        new Error(
          `App Store Connect ${method} ${url.pathname}: HTTP ${response.status}${details ? ` (${details})` : ""}`,
        ),
        { status: response.status },
      );
    }
    return response.status === 204 ? undefined : response.json();
  }

  async list(path) {
    const resources = [];
    const seen = new Set();
    while (path) {
      if (seen.has(path)) throw new Error("Repeated Apple API pagination link");
      seen.add(path);
      const response = await this.request(path);
      if (!Array.isArray(response.data))
        throw new Error("Invalid Apple API resource list");
      resources.push(...response.data);
      path = response.links?.next;
    }
    return resources;
  }
}

export async function prepare(client, version, groupName) {
  if (!/^\d+\.\d+\.\d+$/.test(version))
    throw new Error("Invalid iOS release version");
  const apps = await client.list(
    `/v1/apps?${new URLSearchParams({ "filter[bundleId]": bundleId })}`,
  );
  if (apps.length !== 1)
    throw new Error(`Expected one App Store Connect app for ${bundleId}`);
  const appId = apps[0].id;
  const groups = await client.list(`/v1/apps/${appId}/betaGroups?limit=200`);
  const matching = groups.filter(
    (group) => group.attributes.name === groupName,
  );
  if (
    matching.length !== 1 ||
    matching[0].attributes.isInternalGroup !== true
  ) {
    throw new Error(
      `Configure one internal TestFlight group named ${groupName}`,
    );
  }
  const groupId = matching[0].id;
  const testers = await client.list(
    `/v1/betaGroups/${groupId}/betaTesters?limit=200`,
  );
  if (testers.length === 0)
    throw new Error("The internal TestFlight group has no testers");
  // Production releases are serialized by the existing deployment queue. Keep
  // build numbers increasing across marketing versions, including failed builds.
  const builds = await client.list(
    `/v1/builds?${new URLSearchParams({ "filter[app]": appId, limit: "200" })}`,
  );
  let maximum = 0;
  for (const build of builds) {
    const number = build.attributes.version;
    if (!/^[1-9]\d{0,3}$/.test(number))
      throw new Error(
        `Existing build number is not a supported integer: ${number}`,
      );
    maximum = Math.max(maximum, Number(number));
  }
  if (maximum >= 9999) throw new Error("iOS build number range exhausted");
  return { appId, buildNumber: String(maximum + 1) };
}

export function required(name) {
  if (!process.env[name]) throw new Error(`${name} is required`);
  return process.env[name];
}

export function appleClientFromEnvironment() {
  return new AppStoreConnect({
    keyId: required("APP_STORE_CONNECT_API_KEY_ID"),
    issuerId: required("APP_STORE_CONNECT_API_ISSUER_ID"),
    privateKey: Buffer.from(
      required("APP_STORE_CONNECT_API_KEY_BASE64"),
      "base64",
    ),
  });
}

async function main() {
  const { buildNumber, appId } = await prepare(
    appleClientFromEnvironment(),
    required("IOS_VERSION"),
    required("IOS_INTERNAL_GROUP_NAME"),
  );
  appendFileSync(
    required("GITHUB_OUTPUT"),
    `build_number=${buildNumber}\napp_id=${appId}\n`,
  );
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  main().catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
}
