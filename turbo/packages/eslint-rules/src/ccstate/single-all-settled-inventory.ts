import path from "node:path";

// Reduction-only inventory for #59460 at 3ecff208. Remove entries with the
// corresponding calls. Each count belongs to one exact CallExpression in one
// Platform file. Do not regenerate from the working tree or add new entries.
const inventory: Readonly<Record<string, Readonly<Record<string, number>>>> = {
  "src/lib/ably-auth.ts": {
    // Ably requires the token or an error through its SDK callback.
    "Promise.allSettled([request.token])": 1,
  },
  "src/lib/desktop/clipboard.ts": {
    // A rejected local write offers manual copy for the same revision.
    "Promise.allSettled([writeLocal(kind, data)])": 1,
    // Publish a failed connection without showing idle time as a transfer.
    "Promise.allSettled([session])": 1,
  },
  "src/lib/message-pdf/message-pdf-worker.ts": {
    // Return a fixed failure stage across the worker boundary. The owner cancels by terminating the worker.
    'Promise.allSettled([\n    "kind" in request\n      ? renderMarkdownDocx(request.input)\n      : renderMessagePdf(request),\n  ])': 1,
  },
  "src/lib/message-pdf/worker-client.ts": {
    // Sanitize worker setup errors without disclosing the input document.
    "Promise.allSettled([operation])": 1,
  },
  "src/lib/resource-fetch.ts": {
    // Attach the resource label to a network failure and rethrow the original error.
    "Promise.allSettled([fetchResource(url, {}, signal)])": 1,
  },
  "src/signals/api-client.ts": {
    // Preserve the expired-token 401 when SDK recovery is unavailable.
    "Promise.allSettled([read()])": 1,
  },
  "src/signals/browser/cdp/native.ts": {
    // Only an extension SDK bridge error maps to a CDP connection fault.
    'Promise.allSettled([\n    OkouBrowserClient.connect({\n      runtimeId,\n      signal,\n      transport: {\n        request: (method, params, sessionId, options, requestSignal) => {\n          const late = async (value: unknown) => {\n            if (isRecord(value) && typeof value.sessionId === "string") {\n              await client.requestRaw(\n                "Target.detachFromTarget",\n                { sessionId: value.sessionId },\n                sessionId,\n              );\n            }\n          };\n          if (options?.readOnly) {\n            return client.readRaw(\n              method,\n              params,\n              sessionId,\n              requestSignal ? AbortSignal.any([signal, requestSignal]) : signal,\n            );\n          }\n          return client.requestRaw(\n            method,\n            params,\n            sessionId,\n            method === "Target.attachToBrowserTarget" ||\n              method === "Target.attachToTarget"\n              ? { late }\n              : undefined,\n            signal,\n          );\n        },\n        onEvent: (listener) => {\n          return client.onEvent(listener);\n        },\n      },\n    }),\n  ])': 1,
  },
  "src/signals/browser/cdp/targets.ts": {
    // A refused native window read cannot establish that the window is gone.
    'Promise.allSettled([\n      native.call("getWindow", { windowId }, signal),\n    ])': 1,
  },
  "src/signals/browser/render/canvas.ts": {
    // A corrupt frame triggers decoder recovery. Drawing errors propagate.
    "Promise.allSettled([render(frame)])": 1,
  },
  "src/signals/browser/runtime.ts": {
    // Only known API, network and CDP faults can drive viewer recovery.
    "Promise.allSettled([\n            set(observe$, request, nodes, signal),\n          ])": 1,
  },
  "src/signals/chat-page/gmail-batch-selection.ts": {
    // Only storage denial or quota exhaustion may skip the tab selection checkpoint.
    "Promise.allSettled([set(apply$, owner, change, signal)])": 1,
  },
  "src/signals/instatus-status.ts": {
    // Report invalid status responses and schedule the next service status read.
    "Promise.allSettled([\n          readSummary(config.issuesUrl, round),\n        ])": 1,
  },
  "src/signals/node-tunnel-transport.ts": {
    // Map a refused control channel separately from a transport outage.
    "Promise.allSettled([\n      set(acquireControl$, connectionId, signal),\n    ])": 1,
    // Translate disconnects and malformed replies before releasing the tunnel.
    "Promise.allSettled([\n      fetchNodeJson(session, path, signal),\n    ])": 1,
  },
  "src/signals/okou-page/website-motion-preview.ts": {
    // Only autoplay denial or unsupported media retires the preview.
    "Promise.allSettled([video.play()])": 1,
  },
  "src/signals/patch-preview.ts": {
    // Preserve the original patch text if the diff parser rejects it.
    "Promise.allSettled([parsePatch(patch)])": 1,
  },
  "src/signals/projects/project-local-agent.ts": {
    // A node without this service stops retrying. A lost stream reconnects.
    'Promise.allSettled([\n    nodeTunnelFetch(session, "svc:local-agent", {\n      method: "GET",\n      path,\n      headers: { Accept: "text/event-stream" },\n      signal,\n    }),\n  ])': 1,
  },
  "src/signals/realtime.ts": {
    // Report Ably listener cleanup errors even when teardown starts on abort.
    "Promise.allSettled([\n      Promise.resolve(channel.unsubscribe(topic, callback)),\n    ])": 1,
    // Report failed presence changes without replacing the active subscription.
    "Promise.allSettled([\n      visible ? channel.presence.enter() : channel.presence.leave(),\n    ])": 1,
  },
  "src/views/clerk-options-provider.tsx": {
    // Clerk dialog dismissal is a user choice. Other verification failures propagate.
    "Promise.allSettled([verify({ prompted: false })])": 1,
  },
};

export function legacyCallsForFile(filename: string) {
  const platform = path.resolve(
    import.meta.dirname,
    "../../../../apps/platform",
  );
  const file = path.relative(platform, filename).split(path.sep).join("/");
  const remaining = new Map(Object.entries(inventory[file] ?? {}));
  return (source: string): boolean => {
    const count = remaining.get(source) ?? 0;
    if (count === 0) return false;
    remaining.set(source, count - 1);
    return true;
  };
}
