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
    "Promise.allSettled([this.uploadItem(value, file)])": 1,
    "Promise.allSettled([localContent()])": 1,
    "Promise.allSettled([\n      this.channel.write(Uint8Array.of(...header(kind, 4), ...id)),\n    ])": 1,
    "Promise.allSettled([transfer.receive()])": 1,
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
    "Promise.allSettled([send()])": 1,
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
  "src/signals/browser/cdp/tabs.ts": {
    "Promise.allSettled([changed.promise])": 1,
    "Promise.allSettled([set(cleanup$, attempt, native.signal)])": 1,
  },
  "src/signals/browser/cdp/targets.ts": {
    'Promise.allSettled([\n        client.request(\n          "Browser.getWindowForTarget",\n          { targetId },\n          undefined,\n          undefined,\n          signal,\n        ),\n      ])': 1,
    'Promise.allSettled([\n      native.call("getWindow", { windowId }, signal),\n    ])': 1,
  },
  "src/signals/browser/display/capture-boundary.ts": {
    "Promise.allSettled([\n    readClock(client, sessionId, frame.id, current, signal),\n  ])": 1,
  },
  "src/signals/browser/display/preparation.ts": {
    "Promise.allSettled([\n        set(acquireSnapshot$, signal),\n      ])": 1,
    "Promise.allSettled([\n        set(acquirePrepared$, signal),\n      ])": 1,
  },
  "src/signals/browser/display/sync.ts": {
    "Promise.allSettled([operation])": 1,
    "Promise.allSettled([request.done.promise])": 2,
    "Promise.allSettled([execution.operation])": 1,
  },
  "src/signals/browser/display/transaction.ts": {
    "Promise.allSettled([handoff.begun.promise])": 1,
    "Promise.allSettled([\n        set(prepareFence$, kind, signal),\n      ])": 1,
    "Promise.allSettled([set(invokeRefresh$, signal)])": 1,
    'Promise.allSettled([\n        client.request(\n          "Emulation.clearDeviceMetricsOverride",\n          undefined,\n          target.sessionId,\n        ),\n      ])': 1,
    "Promise.allSettled([set(restore$, signal)])": 1,
    "Promise.allSettled([\n        set(perform$, policy, signal),\n      ])": 1,
    'Promise.allSettled([\n        operation.status === "fulfilled"\n          ? Promise.resolve(operation.value)\n          : set(recover$, policy, operation.reason, signal),\n      ])': 1,
  },
  "src/signals/browser/display/viewport.ts": {
    "Promise.allSettled([completion.promise])": 1,
  },
  "src/signals/browser/input/clipboard.ts": {
    "Promise.allSettled([\n        writeClipboardData(data.promise),\n      ])": 1,
    "Promise.allSettled([selection])": 1,
  },
  "src/signals/browser/input/effects.ts": {
    "Promise.allSettled([\n        client.request(\n          operation.method,\n          operation.params,\n          sessionId,\n          undefined,\n          signal,\n        ),\n      ])": 1,
  },
  "src/signals/browser/input/queue.ts": {
    "Promise.allSettled([set(write$, job, operation)])": 1,
    "Promise.allSettled([\n          set(runJob$, entry, signal),\n        ])": 1,
  },
  "src/signals/browser/input/session.ts": {
    "Promise.allSettled([set(readCaret$, job, signal)])": 1,
    "Promise.allSettled([set(queue.settle$)])": 1,
    'Promise.allSettled([\n        set(queue.write$, job, {\n          method: "Input.imeSetComposition",\n          params: value,\n        }),\n      ])': 1,
  },
  "src/signals/browser/recovery.ts": {
    'Promise.allSettled([\n          set(mode === "image" ? ports.retryImage$ : ports.reconnect$, signal),\n        ])': 1,
  },
  "src/signals/browser/render/canvas.ts": {
    "Promise.allSettled([drain()])": 1,
    "Promise.allSettled([render(frame)])": 1,
  },
  "src/signals/browser/reporting.ts": {
    "Promise.allSettled([promise])": 1,
  },
  "src/signals/browser/runtime.ts": {
    "Promise.allSettled([\n        set(lease.controller.waitForClosed$, signal),\n      ])": 1,
    'Promise.allSettled([\n        (async () => {\n          const addressConnection = get(addressConnection$);\n          if (\n            addressConnection &&\n            !sameRecoveryBinding(addressConnection, lease.identity.connection)\n          ) {\n            set(model.detachAddress$);\n          }\n          set(addressConnection$, lease.identity.connection);\n          set(model.transition$, { type: "reset" });\n          set(\n            native.bind$,\n            nodes.surface.node,\n            nodes.canvas.node,\n            nodes.input.node,\n            owner,\n          );\n          // Native activation measures the mounted canvas after its first paint,\n          // rather than asking a React layout effect to acknowledge the panel.\n          await waitForBrowserPaint(owner);\n          owner.throwIfAborted();\n          observeDisplay(\n            nodes.canvas.node,\n            (size) => {\n              set(observations.measure$, lease, size);\n            },\n            owner,\n          );\n          await set(lease.controller.pause$, get(paused$), owner);\n        })(),\n      ])': 1,
    "Promise.allSettled([\n        set(lease.controller.start$, owner),\n      ])": 1,
    "Promise.allSettled([set(mount$, lease, owner)])": 1,
    "Promise.allSettled([\n        set(resolve$, request, signal),\n      ])": 1,
    "Promise.allSettled([\n            set(observe$, request, nodes, signal),\n          ])": 1,
    "Promise.allSettled([\n            set(observeConnection$, request, mountedNodes, observation),\n          ])": 1,
    "Promise.allSettled([\n        (async () => {\n          await set(lease.controller.selectTab$, targetId, signal);\n          set(confirmLease$, lease, signal);\n        })(),\n      ])": 1,
    "Promise.allSettled([\n        (async () => {\n          const creation = set(lease.controller.createTab$, signal);\n          set(focus.newAddress$);\n          const targetId = await creation;\n          set(confirmLease$, lease, signal);\n          return targetId;\n        })(),\n      ])": 1,
    "Promise.allSettled([\n        (async () => {\n          await set(lease.controller.closeTab$, targetId, signal);\n          set(confirmLease$, lease, signal);\n        })(),\n      ])": 1,
    "Promise.allSettled([\n        set(execute$, lease, action, signal),\n      ])": 1,
  },
  "src/signals/browser/viewer/controller.ts": {
    'Promise.allSettled([\n      (async () => {\n        await set(stream.stop$, signal);\n        progress.phase = "stopped";\n        signal.throwIfAborted();\n        if (!get(alive$)) {\n          throw cancelled();\n        }\n        await set(waitForAdmission$, signal);\n        await set(intent.prepare$);\n        signal.throwIfAborted();\n        if (!get(alive$)) {\n          throw cancelled();\n        }\n        progress.phase = "starting";\n        await set(stream.begin$, get(settings$), signal);\n      })(),\n    ])': 1,
    'Promise.allSettled([\n          (async () => {\n            if (progress.phase !== "stopped") {\n              await set(stream.stop$, attached.frames.signal);\n            }\n            if (!get(alive$)) {\n              throw cancelled();\n            }\n            await set(stream.begin$, get(settings$), signal);\n          })(),\n        ])': 1,
    "Promise.allSettled([\n      set(selected.input.suspend$, signal),\n    ])": 1,
    "Promise.allSettled([\n        set(directory.resolve$, owner.targetId, signal),\n      ])": 1,
    "Promise.allSettled([\n        set(directory.contains$, owner.targetId, signal),\n      ])": 1,
    "Promise.allSettled([\n        (async () => {\n          await set(get(links$).attach$, owner, operation);\n          await set(get(links$).waitReady$, owner, operation);\n        })(),\n      ])": 1,
    "Promise.allSettled([\n          set(confirmFailedSelection$, owner, result.reason, operation),\n        ])": 1,
    "Promise.allSettled([\n        readFavicon(selected.attached.client, selected.attached.sessionId),\n      ])": 1,
    'Promise.allSettled([\n        (async () => {\n          const reply: unknown = await get(clientState$)!.request(\n            "Target.getTargetInfo",\n            { targetId },\n            undefined,\n            undefined,\n            signal,\n          );\n          if (\n            !current() ||\n            !isRecord(reply) ||\n            !isRecord(reply.targetInfo) ||\n            reply.targetInfo.targetId !== targetId ||\n            reply.targetInfo.type !== "page" ||\n            reply.targetInfo.subtype === "prerender"\n          ) {\n            return;\n          }\n          await set(get(directory$)!.assertMember$, targetId, signal);\n          if (current()) {\n            await set(get(links$).selectTab$, targetId, signal);\n          }\n        })(),\n      ])': 1,
    "Promise.allSettled([\n          set(get(get(links$).discovery$)!.start$, lifetime),\n        ])": 1,
    "Promise.allSettled([set(bootstrap$, signal)])": 1,
    "Promise.allSettled([\n          set(get(links$).reconcileSelection$, signal),\n        ])": 1,
    "Promise.allSettled([\n        (async (): Promise<string> => {\n          createdId = await set(tabOpening.open$, operation);\n          return set(\n            publish$,\n            createdId,\n            {\n              client,\n              intent,\n              creation,\n            },\n            signal,\n          );\n        })(),\n      ])": 1,
    "Promise.allSettled([\n          set(resume$, creation, intent, signal),\n        ])": 1,
    'Promise.allSettled([\n        (async () => {\n          await set(get(links$).waitRetirement$, image.targetId, operation);\n          set(assertAvailable$, operation);\n          const settled = get(model.imageRecovery$);\n          if (settled?.owner !== image.owner || settled.phase !== "ready") {\n            throw cancelled();\n          }\n          set(selected.beginImageRetry$);\n          set(get(links$).imageEvent$, {\n            type: "image-retrying",\n            owner: image.owner,\n          });\n          const retry = get(retryStartingGraph$);\n          if (\n            !retry ||\n            retry.selected !== selected ||\n            retry.owner !== image.owner\n          ) {\n            throw cancelled();\n          }\n          await set(selected.presentation.retry$, retry.starting$, operation);\n          operation.throwIfAborted();\n          if (!get(selected.alive$)) {\n            throw cancelled();\n          }\n          set(get(links$).imageEvent$, {\n            type: "image-released",\n            owner: image.owner,\n          });\n          await set(get(links$).waitReady$, selected.attached.owner, operation);\n        })(),\n      ])': 1,
    'Promise.allSettled([\n          paused\n            ? (async () => {\n                const receipt = await set(\n                  retained.presentation.pause$,\n                  display?.waitForIdle$ ?? null,\n                );\n                if (receipt.status === "rejected") {\n                  throw receipt.reason;\n                }\n              })()\n            : set(retained.presentation.resume$, signal),\n        ])': 1,
    "Promise.allSettled([\n          set(retained.input.suspend$, signal),\n        ])": 1,
    'Promise.allSettled([\n        (async () => {\n          // Normal disposal gives original input receipts a bounded chance to\n          // settle before detachment. Failed resources still close immediately.\n          await set(input.drainInput$, signal);\n          signal.throwIfAborted();\n          for (const retirement of get(retirements$).values()) {\n            if (!retirement.receipts) {\n              set(get(links$).detachAttached$, retirement.session.attached);\n            }\n          }\n          // Revoke native observers before terminating the original sockets.\n          // Bootstrap and bridge cleanup may both be waiting on this failing\n          // peer; closing the wire rejects those waits and releases its CDP\n          // sessions without closing any remote tab or window.\n          const failure = get(readinessFailure$);\n          const fault =\n            get(disconnectingState$) && failure instanceof CdpFault\n              ? failure\n              : undefined;\n          const native = get(nativeState$);\n          let reason: BrowserBridgeError | undefined;\n          if (native && !native.signal.aborted && ownsBrowserFailure(fault)) {\n            // Installed native clients completed bootstrap. Give their pending\n            // calls the original resource report owner, not a fresh close error.\n            reason = new BrowserBridgeError("unavailable", {\n              stage: "ready",\n              reason: "closed",\n            });\n            claimBrowserFailure(reason);\n          }\n          const nativeClosed = native?.close(reason);\n          get(framesState$)?.close(fault);\n          get(clientState$)?.close(fault);\n          // Closed wires have rejected every pending request. Join their local\n          // input continuations before owner cancellation can replace the cause;\n          // this no longer waits for any peer acknowledgement.\n          const [nativeCleanup] = await Promise.allSettled([\n            nativeClosed,\n            set(input.settleInput$),\n          ]);\n          if (nativeCleanup.status === "rejected") {\n            throw nativeCleanup.reason;\n          }\n        })(),\n      ])': 1,
  },
  "src/signals/browser/viewer/discovery.ts": {
    "Promise.allSettled([\n        set(directory.contains$, id, signal),\n      ])": 1,
    "Promise.allSettled([\n        set(readRound$, round, get(nodes.refreshScope$), signal),\n      ])": 1,
    "Promise.allSettled([set(readWanted$, signal)])": 1,
  },
  "src/signals/browser/viewer/frame-window.ts": {
    "Promise.allSettled([meanRoundTrip(client, signal)])": 1,
  },
  "src/signals/browser/viewer/screencast.ts": {
    "Promise.allSettled([event.promise])": 2,
    'Promise.allSettled([\n        owner.client.request(\n          "Page.stopScreencast",\n          undefined,\n          owner.sessionId,\n          {\n            late: () => {\n              set(stopConfirmed$, native);\n            },\n          },\n          signal,\n        ),\n      ])': 1,
    "Promise.allSettled(\n        get(native$) === native || !get(alive$) || get(halted$)\n          ? [set(stop$, signal)]\n          : [],\n      )": 1,
    "Promise.allSettled([set(begin$, next, signal)])": 1,
    "Promise.allSettled([set(configureLane$, signal)])": 1,
    'Promise.allSettled([\n        set(acquireLane$, identity, "exclusive", signal),\n      ])': 2,
    "Promise.allSettled([\n        set(runExclusive$, operation$, signal),\n      ])": 1,
    "Promise.allSettled([set(stopLane$, signal)])": 1,
    "Promise.allSettled([\n        set(retryLane$, prepare$, starting$, signal),\n      ])": 1,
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
  "src/signals/node-resources.ts": {
    "Promise.allSettled([\n              set(readResources$, id, viewer$, signal),\n            ])": 1,
  },
  "src/signals/node-tunnel-transport.ts": {
    "Promise.allSettled([\n      set(acquireControl$, connectionId, signal),\n    ])": 1,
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
  "src/signals/okou-page/recent-workflows.ts": {
    "Promise.allSettled([get(owner.readiness$)])": 1,
    "Promise.allSettled([previous])": 1,
  },
  "src/signals/okou-page/settings/connector-account-dialogs.ts": {
    "Promise.allSettled([accountsPromise])": 1,
  },
  "src/signals/okou-page/settings/presentation-format-preference.ts": {
    "Promise.allSettled([previous.save])": 1,
    "Promise.allSettled([save])": 1,
  },
  "src/signals/okou-page/website-motion-preview.ts": {
    "Promise.allSettled([video.play()])": 1,
  },
  "src/signals/onboarding/onboarding-passkey.ts": {
    'Promise.allSettled([\n          create(() => {\n            signal.throwIfAborted();\n            assertCurrent();\n            const user = clerk.user;\n            if (!user) {\n              throw new DOMException("Session changed", "AbortError");\n            }\n            return user.createPasskey();\n          }),\n        ])': 1,
  },
  "src/signals/open-browser-stream.ts": {
    "Promise.allSettled([\n      set(acquireControl$, connectionId, signal),\n    ])": 1,
    "Promise.allSettled([open()])": 1,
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
  "src/signals/remote-desktop-client.ts": {
    "Promise.allSettled([channel.write(data)])": 1,
    "Promise.allSettled([run()])": 1,
  },
  "src/signals/remote-desktop-video.ts": {
    "Promise.allSettled([\n    VideoDecoder.isConfigSupported({ codec, optimizeForLatency: true }),\n  ])": 1,
  },
  "src/signals/remote-desktop.ts": {
    "Promise.allSettled([\n          set(reverify$, signal),\n        ])": 1,
    'Promise.allSettled([\n          set(openBrowserStream$, connectionId, "desktop", signal),\n        ])': 1,
  },
  "src/signals/remote-terminal.ts": {
    "Promise.allSettled([\n            runView(\n              {\n                element,\n                loadRuntime: () => {\n                  return get(terminalRuntime$);\n                },\n                update,\n                close,\n                resume,\n                rtt: () => {\n                  return response.body.session.networkStats?.()?.rttMs;\n                },\n                sidebar: embedded\n                  ? {\n                      active: () => {\n                        return get(embedded.active$);\n                      },\n                      empty: () => {\n                        set(embedded.empty$);\n                      },\n                    }\n                  : undefined,\n                ready: (send) => {\n                  set(client$, { send });\n                },\n              },\n              terminalChannel(stream),\n              owner,\n            ),\n          ])": 1,
    "Promise.allSettled([connect(connectionId)])": 1,
    "Promise.allSettled([channel.send(request)])": 1,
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
