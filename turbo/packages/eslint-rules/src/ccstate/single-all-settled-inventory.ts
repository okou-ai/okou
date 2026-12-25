import path from "node:path";

// Reduction-only inventory for #59460 at 3ecff208. Remove entries with the
// corresponding calls. Each count belongs to one exact CallExpression in one
// Platform file. Do not regenerate from the working tree or add new entries.
const inventory: Readonly<Record<string, Readonly<Record<string, number>>>> = {
  "src/lib/ably-auth.ts": {
    "Promise.allSettled([request.token])": 1,
  },
  "src/lib/desktop/clipboard.ts": {
    "Promise.allSettled([writeLocal(kind, data)])": 1,
    "Promise.allSettled([session])": 1,
  },
  "src/lib/markdown/html-preview-image.ts": {
    "Promise.allSettled([render()])": 1,
  },
  "src/lib/markdown/html-preview.ts": {
    "Promise.allSettled([read()])": 1,
    "Promise.allSettled([loaded.promise])": 1,
  },
  "src/lib/message-pdf/message-pdf-worker.ts": {
    'Promise.allSettled([\n    "kind" in request\n      ? renderMarkdownDocx(request.input)\n      : renderMessagePdf(request),\n  ])': 1,
  },
  "src/lib/message-pdf/worker-client.ts": {
    "Promise.allSettled([operation])": 1,
  },
  "src/lib/read-image-dimensions.ts": {
    "Promise.allSettled([dimensions.promise])": 1,
  },
  "src/lib/resource-fetch.ts": {
    "Promise.allSettled([fetchResource(url, {}, signal)])": 1,
  },
  "src/signals/agent-context.ts": {
    "Promise.allSettled([set(scheduled$, target, signal)])": 1,
  },
  "src/signals/api-client-base.ts": {
    "Promise.allSettled([request])": 1,
  },
  "src/signals/api-client.ts": {
    "Promise.allSettled([read()])": 1,
  },
  "src/signals/artifacts-page/artifact-catalog-signals.ts": {
    "Promise.allSettled([\n      Promise.race([get(artifactCatalog$), Promise.resolve(null)]),\n    ])": 1,
  },
  "src/signals/artifacts-page/create-artifact-catalog-signals.ts": {
    "Promise.allSettled([operation.request])": 1,
    "Promise.allSettled([\n        get(source.firstPage$),\n      ])": 1,
    "Promise.allSettled([get(tab.view.artifacts$)])": 1,
  },
  "src/signals/attachment-resource-url.ts": {
    "Promise.allSettled([get(presignedToken$)])": 1,
    "Promise.allSettled([get(content$)])": 1,
  },
  "src/signals/auth.ts": {
    "Promise.allSettled([\n      clerk.setActive({ organization: orgId }),\n    ])": 1,
  },
  "src/signals/bootstrap.ts": {
    "Promise.allSettled([\n      set(loadFeatureSwitches$, signal),\n    ])": 1,
  },
  "src/signals/browser/cdp/native.ts": {
    'Promise.allSettled([\n    OkouBrowserClient.connect({\n      runtimeId,\n      signal,\n      transport: {\n        request: (method, params, sessionId, options, requestSignal) => {\n          const late = async (value: unknown) => {\n            if (isRecord(value) && typeof value.sessionId === "string") {\n              await client.requestRaw(\n                "Target.detachFromTarget",\n                { sessionId: value.sessionId },\n                sessionId,\n              );\n            }\n          };\n          if (options?.readOnly) {\n            return client.readRaw(\n              method,\n              params,\n              sessionId,\n              requestSignal ? AbortSignal.any([signal, requestSignal]) : signal,\n            );\n          }\n          return client.requestRaw(\n            method,\n            params,\n            sessionId,\n            method === "Target.attachToBrowserTarget" ||\n              method === "Target.attachToTarget"\n              ? { late }\n              : undefined,\n            signal,\n          );\n        },\n        onEvent: (listener) => {\n          return client.onEvent(listener);\n        },\n      },\n    }),\n  ])': 1,
  },
  "src/signals/browser/cdp/targets.ts": {
    'Promise.allSettled([\n      native.call("getWindow", { windowId }, signal),\n    ])': 1,
  },
  "src/signals/browser/render/canvas.ts": {
    "Promise.allSettled([render(frame)])": 1,
  },
  "src/signals/browser/runtime.ts": {
    "Promise.allSettled([\n            set(observe$, request, nodes, signal),\n          ])": 1,
  },
  "src/signals/chat-page/gmail-batch-selection.ts": {
    "Promise.allSettled([set(apply$, owner, change, signal)])": 1,
  },
  "src/signals/clerk-token.ts": {
    "Promise.allSettled([request])": 1,
  },
  "src/signals/export-page/export-page-signals.ts": {
    "Promise.allSettled([get(userExportStatus$)])": 1,
  },
  "src/signals/external/account-reads.ts": {
    "Promise.allSettled([\n      set(loadOnDemand$, demand.promise, signal),\n    ])": 1,
  },
  "src/signals/external/indexeddb-client.ts": {
    "Promise.allSettled([transaction.done])": 1,
  },
  "src/signals/instatus-status.ts": {
    "Promise.allSettled([\n          readSummary(config.issuesUrl, round),\n        ])": 1,
    "Promise.allSettled([initialization])": 1,
  },
  "src/signals/markdown-html-preview.ts": {
    "Promise.allSettled([transition.finished])": 1,
    "Promise.allSettled([paint(block, revision)])": 1,
  },
  "src/signals/mermaid-diagram.ts": {
    "Promise.allSettled([\n        (async (): Promise<File | null> => {\n          const mermaid = await mermaidRuntime;\n          return await renderMermaidDiagramFile(code, mermaid);\n        })(),\n      ])": 1,
  },
  "src/signals/node-tunnel-transport.ts": {
    "Promise.allSettled([\n      set(acquireControl$, connectionId, signal),\n    ])": 1,
    "Promise.allSettled([\n      fetchNodeJson(session, path, signal),\n    ])": 1,
  },
  "src/signals/okou-page/recent-workflows.ts": {
    "Promise.allSettled([get(owner.readiness$)])": 1,
    "Promise.allSettled([previous])": 1,
  },
  "src/signals/okou-page/website-motion-preview.ts": {
    "Promise.allSettled([video.play()])": 1,
  },
  "src/signals/onboarding/onboarding-passkey.ts": {
    'Promise.allSettled([\n          create(() => {\n            signal.throwIfAborted();\n            assertCurrent();\n            const user = clerk.user;\n            if (!user) {\n              throw new DOMException("Session changed", "AbortError");\n            }\n            return user.createPasskey();\n          }),\n        ])': 1,
  },
  "src/signals/patch-preview.ts": {
    "Promise.allSettled([parsePatch(patch)])": 1,
  },
  "src/signals/projects/project-local-agent.ts": {
    'Promise.allSettled([\n    nodeTunnelFetch(session, "svc:local-agent", {\n      method: "GET",\n      path,\n      headers: { Accept: "text/event-stream" },\n      signal,\n    }),\n  ])': 1,
  },
  "src/signals/projects/projects.ts": {
    "Promise.allSettled(previous ? [previous] : [])": 1,
  },
  "src/signals/realtime.ts": {
    "Promise.allSettled([\n      Promise.resolve(channel.unsubscribe(topic, callback)),\n    ])": 1,
    "Promise.allSettled([\n      visible ? channel.presence.enter() : channel.presence.leave(),\n    ])": 1,
  },
  "src/signals/reverification.ts": {
    "Promise.allSettled([presenter.prompt()])": 1,
  },
  "src/signals/route.ts": {
    "Promise.allSettled([\n    set(currentRoute.setup, routeSignal),\n  ])": 1,
  },
  "src/signals/utils.ts": {
    "Promise.allSettled([promise])": 1,
    "Promise.allSettled([bucket.active])": 1,
  },
  "src/signals/voice-io/voice-draft-transcription.ts": {
    "Promise.allSettled([result])": 1,
  },
  "src/views/clerk-options-provider.tsx": {
    "Promise.allSettled([verify({ prompted: false })])": 1,
  },
  "src/views/okou-page/artifact-actions.tsx": {
    "Promise.allSettled([operation])": 1,
  },
  "src/views/okou-page/remote-service-permissions.tsx": {
    "Promise.allSettled([save(device.id, body, signal)])": 1,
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
