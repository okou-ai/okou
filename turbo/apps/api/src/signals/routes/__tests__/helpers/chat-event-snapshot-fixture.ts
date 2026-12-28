import { gunzipSync } from "node:zlib";
import { chatEventRowSchema } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { PgDiagnostics } from "../../../../lib/pg-diagnostics";
import { withRequestRuntime } from "../../../../lib/request-runtime";
import { chatThreadRoutes } from "../../chat-threads";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createChatFilesBddApi } from "./api-bdd-chat-files";
import { createRouteMocks } from "./route-test";

export async function downloadSnapshotRows(url: string) {
  const download = await fetch(url);
  if (download.status !== 200) {
    throw new Error(`Snapshot download failed with ${download.status}`);
  }
  const body = gunzipSync(await download.arrayBuffer()).toString("utf8");
  if (!body.endsWith("\n")) {
    throw new Error("Expected newline-terminated snapshot rows");
  }
  return body
    .slice(0, -1)
    .split("\n")
    .map((line) => {
      return chatEventRowSchema.parse(JSON.parse(line));
    });
}

export function createChatEventSnapshotFixture(context: TestContext) {
  const bdd = createBddApi(context);
  const chat = createChatFilesBddApi(context);
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });

  function events(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return setupApp({ context, routes: chatThreadRoutes })(
      chatThreadEventsContract,
    );
  }

  async function sendAuto(
    actor: ApiTestUser,
    body: Parameters<typeof chat.requestSendEvent>[1],
  ): Promise<string> {
    const sent = await chat.requestSendEvent(actor, body, [201]);
    if (sent.status !== 201) {
      throw new Error("Expected the prompt to be accepted");
    }
    return sent.body.threadId;
  }

  async function coldStartRows(owner: ApiTestUser, threadId: string) {
    const cold = await accept(
      events(owner).rows({
        headers,
        params: { threadId },
        query: { sinceSeqId: 0 },
      }),
      [200],
    );
    const rows = cold.body.rows;
    const [first, second] = rows;
    if (!first || !second) {
      throw new Error("Expected at least two raw rows");
    }
    return { rows, first, second };
  }

  /** Bind only the external R2 failure. The route still uses its case-owned database. */
  function withUnavailableR2Object<T>(
    failure: Error | null,
    request: () => Promise<T>,
  ) {
    function unexpected(): never {
      throw new Error("Unexpected Worker operation");
    }
    return withRequestRuntime(
      {
        signal: context.signal,
        dbDiagnostics: new PgDiagnostics(),
        database: unexpected,
        observeHttp() {},
        traceQuery(_name, execute) {
          return execute({ setAttributes() {} });
        },
        storage: {
          USER_STORAGES_BUCKET: {
            get() {
              return failure === null
                ? Promise.resolve(null)
                : Promise.reject(failure);
            },
            head: unexpected,
            put: unexpected,
            delete: unexpected,
            list: unexpected,
            createMultipartUpload: unexpected,
            resumeMultipartUpload: unexpected,
          },
        },
      },
      request,
    );
  }

  return {
    bdd,
    chat,
    headers,
    events,
    sendAuto,
    coldStartRows,
    withUnavailableR2Object,
  };
}
