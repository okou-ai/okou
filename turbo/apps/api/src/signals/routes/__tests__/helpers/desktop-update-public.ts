import { randomUUID } from "node:crypto";

import { desktopUpdatesContract } from "@okouai/api-contracts/contracts/desktop-updates";
import { HttpResponse, http } from "msw";

import { createApp } from "../../../../app-factory";
import type { TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";

import { mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { desktopUpdateRoutes } from "../../desktop-updates";

const TEST_APP_ROUTES = Object.freeze([...desktopUpdateRoutes]);

const LEGACY_OKOU_DESKTOP_UPDATE_MANIFEST_URL =
  "https://github.com/okou-ai/okou/releases/download/okou-desktop-updates/okou-desktop-update-manifest.json";

interface DesktopUpdateRelease {
  readonly version: string;
  readonly name?: string;
  readonly notes?: string;
  readonly pubDate: string;
  readonly platforms: Record<string, Record<string, { readonly url: string }>>;
}

interface DesktopUpdateManifest {
  readonly schemaVersion: 1;
  readonly product: "okou";
  readonly channels: Record<
    string,
    { readonly latest: string; readonly blocked?: readonly string[] }
  >;
  readonly releases: Record<string, DesktopUpdateRelease>;
}

export function createDesktopUpdatePublicApi(context: TestContext) {
  /** The stored manifest is keyed by URL, so each case reads its own. */
  function caseManifestUrl(): string {
    const manifestUrl = `https://static.okou.io/desktop-updates/${randomUUID()}/manifest.json`;
    mockEnv("DESKTOP_UPDATE_MANIFEST_URL", manifestUrl);
    return manifestUrl;
  }

  function client() {
    return setupApp({ context, routes: desktopUpdateRoutes })(
      desktopUpdatesContract,
    );
  }

  function appRequest(path: string): Promise<Response> {
    return Promise.resolve(
      createApp({ signal: context.signal, routes: TEST_APP_ROUTES }).request(
        path,
        { method: "GET" },
      ),
    );
  }

  function mockDesktopUpdateManifest(
    manifest: DesktopUpdateManifest,
    manifestUrl = caseManifestUrl(),
  ): void {
    server.use(
      http.get(manifestUrl, () => {
        return HttpResponse.json(manifest);
      }),
    );
  }

  function stableManifest(
    latest: string,
    releases: DesktopUpdateManifest["releases"],
    blocked: readonly string[] = [],
  ): DesktopUpdateManifest {
    return {
      schemaVersion: 1,
      product: "okou",
      channels: {
        stable: { latest, blocked: [...blocked] },
      },
      releases,
    };
  }

  function darwinArm64Release(version: string, url: string) {
    return {
      version,
      name: `Okou ${version}`,
      notes: `Release ${version}`,
      pubDate: "2026-06-08T00:00:00.000Z",
      platforms: {
        darwin: {
          arm64: { url },
        },
      },
    };
  }

  function okouZipUrl(version: string): string {
    return `https://github.com/okou-ai/okou/releases/download/okou-desktop-v${version}/Okou-darwin-arm64-${version}.zip`;
  }

  function appcastRequest() {
    return appRequest(
      "/api/desktop/updates/ai-okou-desktop/stable/darwin/arm64/appcast.xml",
    );
  }
  /** Serve one response per upstream read; the last one repeats. */
  function serveManifestResponses(
    responses: readonly [() => Response, ...(() => Response)[]],
  ): void {
    const remaining = [...responses];
    server.use(
      http.get(caseManifestUrl(), () => {
        const next = remaining.length > 1 ? remaining.shift() : remaining[0];
        return next?.() ?? HttpResponse.error();
      }),
    );
  }

  return {
    client,
    appcastRequest,
    serveManifestResponses,
    appRequest,
    mockDesktopUpdateManifest,
    stableManifest,
    darwinArm64Release,
    okouZipUrl,
    LEGACY_OKOU_DESKTOP_UPDATE_MANIFEST_URL,
  };
}
