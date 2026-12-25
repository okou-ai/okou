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
    "Promise.allSettled([send()])": 1,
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
  "src/signals/chat-page/artifact-card-signals.ts": {
    "Promise.allSettled([get(artifactReads.detail$)])": 1,
  },
  "src/signals/chat-page/attachment-panel.ts": {
    "Promise.allSettled([get(reads.detail$)])": 1,
  },
  "src/signals/chat-page/browser-session-block.ts": {
    "Promise.allSettled([request])": 1,
    "Promise.allSettled([\n    accept(\n      createClient(browserContract).leaseByThread({\n        params: { threadId },\n        body: {},\n        fetchOptions: { signal },\n      }),\n      [200, 404, 409, 500, 502, 503, 504],\n      signal,\n      AUTHORIZATION_OPTIONS,\n    ),\n  ])": 1,
    'Promise.allSettled([\n      browserAuthorizationResult(\n        accept(\n          get(apiClient$)(browserContract).open({\n            params: { threadId: descriptor.threadId },\n            ...(lifetime.scope.mode === "viewer"\n              ? { query: { viewer: "native" as const } }\n              : {}),\n            body: {\n              ...(initialDisplay ? { initialDisplay } : {}),\n              ...(operationId ? { operationId } : {}),\n            },\n            fetchOptions: { signal },\n          }),\n          [200],\n          signal,\n          AUTHORIZATION_OPTIONS,\n        ),\n      ),\n    ])': 1,
  },
  "src/signals/chat-page/chat-event-change-registry.ts": {
    "Promise.allSettled([\n      set(handler.command$, signal),\n    ])": 1,
  },
  "src/signals/chat-page/chat-layout.ts": {
    "Promise.allSettled([\n      waitForBrowserPaint(restoreSignal),\n    ])": 1,
  },
  "src/signals/chat-page/chat-message-pdf.ts": {
    "Promise.allSettled([\n      accept(\n        get(apiClient$)(chatThreadPdfFilenameContract).generate({\n          params: { threadId: threadId },\n          body: { eventIds: [...eventIds] },\n          fetchOptions: { signal: signal },\n        }),\n        [200],\n        signal,\n        { showErrorToast: false },\n      ),\n    ])": 1,
  },
  "src/signals/chat-page/chat-run-usage.ts": {
    "Promise.allSettled([get(run.estimate$)])": 1,
  },
  "src/signals/chat-page/chat-thread-draft.ts": {
    "Promise.allSettled([\n        get(draft.composerDraftHandoff$)\n          ? set(draft.finishComposerDraftHandoff$, restored, signal)\n          : set(draft.reconcileComposerDraft$, signal),\n      ])": 1,
    "Promise.allSettled([set(save$, signal)])": 1,
  },
  "src/signals/chat-page/chat-thread-mark-read.ts": {
    "Promise.allSettled([\n      accept(\n        client.markRead({\n          params: { id: threadId },\n          fetchOptions: { signal },\n        }),\n        [200],\n        signal,\n      ),\n    ])": 1,
  },
  "src/signals/chat-page/chat-thread-remote-signals.ts": {
    "Promise.allSettled([pending.promise])": 1,
    "Promise.allSettled([sent])": 1,
    'Promise.allSettled([\n            set(write$, "clear", signal),\n          ])': 1,
  },
  "src/signals/chat-page/chat-thread-sharing.ts": {
    "Promise.allSettled([\n        Promise.all([copied, creation]),\n      ])": 1,
  },
  "src/signals/chat-page/gmail-batch-selection.ts": {
    // Only storage denial or quota exhaustion may skip the tab selection checkpoint.
    "Promise.allSettled([set(apply$, owner, change, signal)])": 1,
  },
  "src/signals/chat-page/gmail-reviewed-send.ts": {
    "Promise.allSettled([\n        accept(\n          submit({\n            params: { mailDraftId },\n            body: { messageId: operation.draft.gmailMessageId, answer },\n            fetchOptions: { signal },\n          }),\n          [200, 202, 204],\n          signal,\n        ),\n      ])": 1,
  },
  "src/signals/chat-page/image-panel.ts": {
    'Promise.allSettled([\n      set(\n        queryChatEventDatabase$,\n        { ...range, consistency: "catch-up" },\n        signal,\n      ),\n    ])': 1,
    "Promise.allSettled([\n            get(artifactReads.detail$),\n          ])": 1,
  },
  "src/signals/chat-page/mail-draft-batch.ts": {
    "Promise.allSettled([readPromise])": 1,
    "Promise.allSettled([request])": 2,
  },
  "src/signals/chat-page/mail-draft-review.ts": {
    "Promise.allSettled([\n        readHeaders(\n          client,\n          batchId,\n          (lines) => {\n            collectReviewItems(lines, receipts, batch);\n            flush();\n          },\n          signal,\n        ),\n      ])": 1,
  },
  "src/signals/chat-page/mail-draft.ts": {
    "Promise.allSettled([\n        canContinueBatch\n          ? readMailDraft(\n              { client: get(apiClient$), id: context.descriptor.mailDraftId },\n              signal,\n            )\n          : get(draft$),\n      ])": 1,
    "Promise.allSettled([\n        set(reviewed.write$, action, read.value, signal),\n      ])": 1,
  },
  "src/signals/chat-page/project-fold-motion.ts": {
    "Promise.allSettled([animation.finished])": 1,
  },
  "src/signals/chat-page/remote-device-approval-block.ts": {
    "Promise.allSettled([get(remoteDeviceDirectory$)])": 1,
  },
  "src/signals/chat-page/send-raw-event.ts": {
    "Promise.allSettled([\n      sendChatEvent(client, body, signal, direction),\n    ])": 1,
  },
  "src/signals/chat-page/thread-mail.ts": {
    "Promise.allSettled([\n        accept(\n          client.sendDrafts({\n            body: {\n              mailDraftIds: activeDrafts.map((draft) => {\n                return draft.mailDraftId;\n              }),\n            },\n            fetchOptions: { signal },\n          }),\n          [200],\n          signal,\n        ),\n      ])": 1,
    "Promise.allSettled([\n          set(\n            draft.mutate$,\n            {\n              action: target.action,\n              canContinueBatch: canDispatch,\n              reviewedMessageId: selectedGmailReviewId(mail),\n            },\n            signal,\n          ),\n        ])": 1,
    'Promise.allSettled([\n      target.action === "send" && !review\n        ? set(\n            runServerBatchSend$,\n            { target, drafts, counters },\n            ownerSignal,\n            signal,\n          )\n        : set(runSequential$, { target, drafts, counters, review }, signal),\n    ])': 1,
  },
  "src/signals/chat-page/tool-panel.ts": {
    "Promise.allSettled([\n        set(setupAttachmentPanel$, threadId, id, panel, signal),\n      ])": 1,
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
  "src/signals/oauth-consent-page-setup.ts": {
    "Promise.allSettled([\n      set(verifyConsent$, signal),\n    ])": 1,
  },
  "src/signals/okou-page/chat-draft.ts": {
    "Promise.allSettled([\n        uploadResource(\n          uploadUrl,\n          body,\n          headers,\n          { ...context, attempt: attempts },\n          attemptSignal,\n        ),\n      ])": 1,
    'Promise.allSettled([\n              uploadPart(\n                part.uploadUrl,\n                file.slice(start, end, prepared.body.contentType),\n                { "content-type": prepared.body.contentType },\n                {\n                  file_id: prepared.body.id,\n                  file_size: size,\n                  part_number: part.partNumber,\n                  part_count: multipart.parts.length,\n                  onProgress: (bytes) => {\n                    if (uploadedBytes$ && bytes > transferredBytes) {\n                      const delta = bytes - transferredBytes;\n                      transferredBytes = bytes;\n                      set(uploadedBytes$, (total) => {\n                        return total + delta;\n                      });\n                    }\n                  },\n                },\n                signal,\n              ),\n            ])': 1,
    'Promise.allSettled([\n      uploadPart(\n        prepared.body.uploadUrl,\n        file,\n        {\n          "content-type": prepared.body.contentType,\n          ...prepared.body.uploadHeaders,\n        },\n        {\n          file_id: prepared.body.id,\n          file_size: size,\n          part_number: 1,\n          part_count: 1,\n          onProgress: (bytes) => {\n            if (uploadedBytes$) {\n              set(uploadedBytes$, (previous) => {\n                return Math.max(previous, bytes);\n              });\n            }\n          },\n        },\n        signal,\n      ),\n    ])': 1,
    "Promise.allSettled([promise])": 1,
    "Promise.allSettled([upload])": 1,
  },
  "src/signals/okou-page/composer-artifact-suggestions.ts": {
    "Promise.allSettled([\n        get(entry.candidates$),\n      ] as const)": 1,
  },
  "src/signals/okou-page/composer-home.ts": {
    "Promise.allSettled([\n      waitForBrowserPaint(paintSignal),\n    ])": 1,
  },
  "src/signals/okou-page/composer-tools.ts": {
    "Promise.allSettled([previous])": 1,
  },
  "src/signals/okou-page/for-you.ts": {
    "Promise.allSettled([\n      Promise.race([summary, undefined]),\n    ])": 1,
  },
  "src/signals/okou-page/google-drive-picker.ts": {
    "Promise.allSettled([\n    downloadGoogleDriveAttachment(file, accessToken, signal),\n  ])": 1,
    "Promise.allSettled([\n      accept(\n        get(apiClient$)(googleDrivePickerContract).getConfig({}),\n        [200],\n        undefined,\n        { showErrorToast: false },\n      ),\n    ])": 1,
    "Promise.allSettled([\n        set(pickDriveFiles$, options, ready.choice, ready.config, signal),\n      ])": 1,
  },
  "src/signals/okou-page/platform-feed-events.ts": {
    "Promise.allSettled([\n      accept(\n        get(apiClient$)(feedContract).dismiss({\n          params: { id: item.id },\n          fetchOptions: { signal },\n        }),\n        [204, 404],\n        signal,\n        { showErrorToast: false },\n      ),\n    ])": 1,
  },
  "src/signals/okou-page/settings/connector-account-dialogs.ts": {
    "Promise.allSettled([accountsPromise])": 1,
  },
  "src/signals/okou-page/settings/presentation-format-preference.ts": {
    "Promise.allSettled([previous.save])": 1,
    "Promise.allSettled([save])": 1,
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
