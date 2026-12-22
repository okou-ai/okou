import { DESKTOP_UPDATE_LINE_OKOU } from "@okouai/api-contracts/contracts/desktop-updates";
import { accept } from "@okouai/connectors/accept";
import { command } from "ccstate";
import { literal, object, string } from "zod";
import { setResHeader$ } from "../context/hono";
import { loadDesktopUpdateRelease$ } from "../services/desktop-updates.service";
import { settle } from "../utils";

const NODE_UPDATE_MANIFEST_URL =
  "https://static.okou.io/node-updates/okou/manifest.json";

const manifest = object({
  schemaVersion: literal(1),
  version: string().regex(/^\d+\.\d+\.\d+$/u),
});
async function latestNode(signal: AbortSignal) {
  const response = await accept(
    fetch(NODE_UPDATE_MANIFEST_URL, {
      signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
    }),
    [200],
  );
  return manifest.parse(await response.json()).version;
}

// Release availability is independent for each product and must never block the directory.
export const computerReleases$ = command(
  async ({ set }, signal: AbortSignal) => {
    const [node, desktop] = await Promise.all([
      settle(latestNode(signal), signal),
      settle(
        set(
          loadDesktopUpdateRelease$,
          {
            line: DESKTOP_UPDATE_LINE_OKOU,
            channel: "stable",
            platform: "darwin",
            arch: "arm64",
          },
          signal,
        ),
        signal,
      ),
    ]);
    signal.throwIfAborted();
    set(setResHeader$, "Cache-Control", "private, max-age=300");
    return {
      status: 200 as const,
      body: {
        node: node.ok ? node.value : null,
        desktop: desktop.ok ? (desktop.value?.version ?? null) : null,
      },
    };
  },
);
