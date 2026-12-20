import { generateKeyPairSync, verify } from "node:crypto";
import { build } from "esbuild";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { expect, it, onTestFinished } from "vitest";
import { number, object, string } from "zod";
import {
  appStoreConnectIndividualKeyProvider,
  appStoreConnectTeamKeyProvider,
} from "../app-store-connect/provider";

async function refreshInWorker(
  kind: "individual" | "team",
  inputs: Record<string, string>,
) {
  // Exercise the actual provider with the API Worker's Node compatibility layer.
  const {
    outputFiles: [worker],
  } = await build({
    stdin: {
      resolveDir: import.meta.dirname,
      contents: `
        import {
          appStoreConnectIndividualKeyProvider as individual,
          appStoreConnectTeamKeyProvider as team,
        } from "../app-store-connect/provider";
        export default {
          async fetch(request) {
            const { kind, inputs } = await request.json();
            const provider = kind === "team" ? team : individual;
            return Response.json(await provider.access.refresh({ inputs }, request.signal));
          },
        };
      `,
    },
    bundle: true,
    platform: "node",
    format: "esm",
    write: false,
    logLevel: "error",
  });
  if (!worker) {
    throw new Error("Missing App Store Connect Worker bundle");
  }
  const runtime = new Miniflare(
    convertV4MiniflareOptions({
      name: "app-store-connect",
      script: worker.text,
      modules: true,
      compatibilityDate: "2026-09-02",
      compatibilityFlags: ["nodejs_compat"],
      cf: false,
      telemetry: { enabled: false },
    }),
  );
  onTestFinished(() => {
    return runtime.dispose();
  });
  const response = await runtime.dispatchFetch("https://worker.test/", {
    method: "POST",
    body: JSON.stringify({ kind, inputs }),
  });
  expect(response.status).toBe(200);
  return object({
    outputs: object({ accessToken: string() }),
    expiresIn: number(),
  }).parse(await response.json());
}

it.each([
  ["individual", "Node"],
  ["team", "Node"],
  ["individual", "workerd"],
  ["team", "workerd"],
] as const)(
  "issues a verifiable short-lived ES256 bearer for an Apple %s key in %s",
  async (kind, runtime) => {
    const pair = generateKeyPairSync("ec", { namedCurve: "P-256" });
    const inputs = {
      keyId: "TESTKEY",
      privateKey: Buffer.from(
        pair.privateKey.export({ type: "pkcs8", format: "pem" }),
      ).toString("base64"),
    };
    const teamInputs = { ...inputs, issuerId: "team-issuer" };
    const signal = new AbortController().signal;
    const before = Math.floor(Date.now() / 1000);
    let result;
    if (runtime === "workerd") {
      result = await refreshInWorker(
        kind,
        kind === "team" ? teamInputs : inputs,
      );
    } else if (kind === "team") {
      result = await appStoreConnectTeamKeyProvider.access.refresh(
        { inputs: teamInputs },
        signal,
      );
    } else {
      result = await appStoreConnectIndividualKeyProvider.access.refresh(
        { inputs },
        signal,
      );
    }
    const [header, claims, signature] = result.outputs.accessToken.split(".");
    if (!header || !claims || !signature)
      throw new Error("Missing JWT segment");
    expect(
      verify(
        "sha256",
        Buffer.from(`${header}.${claims}`),
        {
          key: pair.publicKey,
          dsaEncoding: "ieee-p1363",
        },
        Buffer.from(signature, "base64url"),
      ),
    ).toBe(true);
    expect(JSON.parse(Buffer.from(header, "base64url").toString())).toEqual({
      alg: "ES256",
      kid: "TESTKEY",
      typ: "JWT",
    });
    const payload = JSON.parse(Buffer.from(claims, "base64url").toString());
    expect(payload).toEqual({
      ...(kind === "team" ? { iss: "team-issuer" } : { sub: "user" }),
      aud: "appstoreconnect-v1",
      iat: expect.any(Number),
      exp: payload.iat + result.expiresIn,
    });
    expect(payload.iat).toBeGreaterThanOrEqual(before);
    expect(payload.iat).toBeLessThanOrEqual(Math.floor(Date.now() / 1000));
    expect(result.expiresIn).toBeGreaterThan(0);
    expect(result.expiresIn).toBeLessThanOrEqual(20 * 60);
  },
);
