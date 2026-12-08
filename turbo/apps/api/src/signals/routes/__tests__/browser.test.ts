import { randomUUID } from "node:crypto";
import {
  browserAuthorizationRequestsContract,
  browserContract,
} from "@okouai/api-contracts/contracts/browser";
import { browserUserActionsContract } from "@okouai/api-contracts/contracts/browser-user-actions";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { browserRoutes } from "../browser";
import { browserAuthorizationRoutes } from "../browser-authorization";
import { browserUserActionRoutes } from "../browser-user-actions";
import { userPreferencesRoutes } from "../user-preferences";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createBrowserFixtures,
  MINUTE,
  PROVIDER_URL,
  START,
} from "./helpers/browser-fixture";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicComputerUseHosts } from "./helpers/public-computer-use-hosts";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bddApi = createBddApi(context);
const runsApi = createRunsApi(context);
const chatApi = createChatFilesBddApi(context);
const browserFixtures = createBrowserFixtures(context);
const sessionHeaders = Object.freeze({
  authorization: "Bearer clerk-session",
});
const FILE_NODE_ID = 201;
const HOUR = 60 * MINUTE;
const NOTE_FILE_CONTENT = "note";
const NOTE_FILE = Object.freeze({
  name: "note.txt",
  type: "text/plain",
  size: NOTE_FILE_CONTENT.length,
});

function browserClient() {
  return setupApp({ context, routes: browserRoutes })(browserContract);
}

function userActionsClient() {
  return setupApp({ context, routes: browserUserActionRoutes })(
    browserUserActionsContract,
  );
}

function authorizationClient(baseUrl?: string) {
  return setupApp({
    context,
    routes: browserAuthorizationRoutes,
    ...(baseUrl === undefined ? {} : { baseUrl }),
  })(browserAuthorizationRequestsContract);
}

function userPreferencesClient() {
  return setupApp({ context, routes: userPreferencesRoutes })(
    userPreferencesContract,
  );
}

async function listThreadEvents(actor: ApiTestUser) {
  const response = await chatApi.requestThreadEvents(actor, {}, [200]);
  if (response.status !== 200) {
    throw new Error(
      `Expected 200 thread events response, got ${String(response.status)}`,
    );
  }
  return response.body.events;
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return sessionHeaders;
}

async function disableRemoteDevices(actor: ApiTestUser): Promise<void> {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
    { [FeatureSwitchKey.RemoteDevices]: false },
  );
}

function bearerHeaders(token: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return { authorization: `Bearer ${token}` };
}

function requireActiveWindow(
  session: Awaited<ReturnType<typeof browserFixtures.view>>,
) {
  if (session.status !== "active") {
    throw new Error("Expected an active Browser session");
  }
  return session.window;
}

function findWindowTarget(
  provider: ReturnType<typeof browserFixtures.profileProvider>,
  windowId: number,
) {
  const target = [...provider.native.targets.values()].find((entry) => {
    return entry.windowId === windowId;
  });
  if (!target) {
    throw new Error(`Expected target in window ${String(windowId)}`);
  }
  return target;
}

function isoAt(timestampMs: number): string {
  const previous = nowDate().getTime();
  mockNow(timestampMs);
  const formatted = nowDate().toISOString();
  mockNow(previous);
  return formatted;
}

function extractAuthorizationToken(authorizationUrl: string): string {
  const parsed = new URL(authorizationUrl);
  const prefix = "/browser/authorize/";
  if (!parsed.pathname.startsWith(prefix)) {
    throw new Error(`Unexpected authorization URL path: ${parsed.pathname}`);
  }
  return decodeURIComponent(parsed.pathname.slice(prefix.length));
}

interface ObservedFile {
  readonly name: string;
  readonly size: number;
  readonly type: string;
}

interface FileWriteRecord {
  readonly targetId: string;
  readonly operation: string;
  readonly files: readonly ObservedFile[];
}

function parseWrittenFiles(raw: unknown): ObservedFile[] {
  if (!Array.isArray(raw)) {
    return [];
  }
  return raw.flatMap((entry) => {
    if (
      typeof entry === "object" &&
      entry !== null &&
      "name" in entry &&
      "size" in entry &&
      "type" in entry &&
      typeof entry.name === "string" &&
      typeof entry.size === "number" &&
      typeof entry.type === "string"
    ) {
      return [{ name: entry.name, size: entry.size, type: entry.type }];
    }
    return [];
  });
}

function installFileInputCommands(
  provider: ReturnType<typeof browserFixtures.profileProvider>,
  options: { readonly initialFiles?: readonly ObservedFile[] } = {},
) {
  let files: ObservedFile[] = [...(options.initialFiles ?? [])];
  let nodeMissing = false;
  const writes: FileWriteRecord[] = [];
  const nodeByObjectId = new Map<
    string,
    { readonly targetId: string; readonly backendNodeId: number }
  >();

  function handleRuntimeCallFunctionOn(
    targetId: string,
    params: Record<string, unknown>,
  ) {
    const fn = String(params.functionDeclaration ?? "");
    const objectId = String(params.objectId ?? "");
    const resolved = nodeByObjectId.get(objectId);
    if (fn.includes("supportedInputTypes")) {
      return {
        result: {
          value: [
            resolved?.backendNodeId === FILE_NODE_ID
              ? {
                  tagName: "INPUT",
                  inputType: "file",
                  connected: true,
                  mainDocument: true,
                  writable: true,
                  siteRequired: false,
                  multiple: true,
                  accept: ".txt",
                  files: [...files],
                }
              : null,
          ],
        },
      };
    }
    const args = Array.isArray(params.arguments)
      ? (params.arguments as readonly { readonly value?: unknown }[])
      : [];
    if (fn.includes("DataTransfer")) {
      const operation = String(args[1]?.value ?? "");
      const incoming = parseWrittenFiles(args[2]?.value);
      writes.push({ targetId, operation, files: incoming });
      if (operation === "clear") {
        files = [];
      } else if (operation === "replace") {
        files = [...incoming];
      }
      return { result: { value: true } };
    }
    if (fn.includes("JSON.stringify(expected)")) {
      return { result: { value: true } };
    }
    return { result: { value: true } };
  }

  provider.native.command = (command) => {
    const targetId = command.sessionId?.startsWith("page-")
      ? command.sessionId.slice("page-".length)
      : "";
    if (command.method === "Target.attachToTarget") {
      return { sessionId: `page-${String(command.params.targetId)}` };
    }
    if (command.method === "Page.getFrameTree") {
      const target = provider.native.targets.get(targetId);
      return {
        frameTree: {
          frame: {
            id: "main-frame",
            loaderId: "loader-1",
            url: target?.url ?? "about:blank",
          },
        },
      };
    }
    if (command.method === "Page.createIsolatedWorld") {
      return { executionContextId: 1 };
    }
    if (command.method === "DOM.resolveNode") {
      if (nodeMissing) {
        return new Error("No node with given id found");
      }
      const backendNodeId = Number(command.params.backendNodeId);
      const objectId = `node-${targetId}-${String(backendNodeId)}`;
      nodeByObjectId.set(objectId, { targetId, backendNodeId });
      return { object: { objectId } };
    }
    if (command.method === "Runtime.callFunctionOn") {
      return handleRuntimeCallFunctionOn(targetId, command.params);
    }
    throw new Error(`Unexpected input CDP command: ${command.method}`);
  };

  return {
    writes,
    getFiles() {
      return files;
    },
    setNodeMissing(missing: boolean) {
      nodeMissing = missing;
    },
  };
}

function commandInputKey(command: unknown): string | undefined {
  if (
    typeof command === "object" &&
    command !== null &&
    "input" in command &&
    typeof command.input === "object" &&
    command.input !== null &&
    "Key" in command.input &&
    typeof command.input.Key === "string"
  ) {
    return command.input.Key;
  }
  return undefined;
}

function commandDeleteKeys(command: unknown): readonly string[] {
  if (
    typeof command === "object" &&
    command !== null &&
    "input" in command &&
    typeof command.input === "object" &&
    command.input !== null &&
    "Delete" in command.input &&
    typeof command.input.Delete === "object" &&
    command.input.Delete !== null &&
    "Objects" in command.input.Delete &&
    Array.isArray(command.input.Delete.Objects)
  ) {
    return command.input.Delete.Objects.flatMap((entry: unknown) => {
      return typeof entry === "object" &&
        entry !== null &&
        "Key" in entry &&
        typeof entry.Key === "string"
        ? [entry.Key]
        : [];
    });
  }
  return [];
}

function installStagedFileStorage() {
  const staged = new Map<string, Buffer>();
  const signedKeys: string[] = [];
  const previousSend = context.mocks.s3.send.getMockImplementation();
  const previousSigned = context.mocks.s3.getSignedUrl.getMockImplementation();

  context.mocks.s3.getSignedUrl.mockImplementation(
    (client: unknown, command: unknown, options: unknown) => {
      const key = commandInputKey(command);
      if (key?.startsWith("browser-native-input/")) {
        signedKeys.push(key);
        return Promise.resolve(
          `https://storage.example.test/${encodeURIComponent(key)}`,
        );
      }
      if (previousSigned) {
        return previousSigned(client, command, options);
      }
      return Promise.resolve("https://storage.example.test/signed");
    },
  );

  context.mocks.s3.send.mockImplementation(
    (command: unknown, options?: unknown) => {
      const name =
        typeof command === "object" && command !== null
          ? command.constructor.name
          : "";
      const key = commandInputKey(command);
      if (
        name === "GetObjectCommand" &&
        key?.startsWith("browser-native-input/")
      ) {
        const stored = staged.get(key);
        if (stored !== undefined) {
          return Promise.resolve({
            ContentLength: stored.length,
            ETag: '"staged-etag"',
            Body: {
              async *[Symbol.asyncIterator]() {
                yield stored;
              },
            },
          });
        }
        return Promise.reject(
          Object.assign(new Error(`NoSuchKey: ${key}`), { name: "NoSuchKey" }),
        );
      }
      if (name === "DeleteObjectsCommand") {
        const keys = commandDeleteKeys(command);
        if (
          keys.some((entry) => {
            return entry.startsWith("browser-native-input/");
          })
        ) {
          for (const entry of keys) {
            staged.delete(entry);
          }
          return Promise.resolve({ Deleted: [] });
        }
      }
      if (previousSend) {
        return previousSend(command, options);
      }
      return Promise.resolve({});
    },
  );

  return {
    stageLast(content: string) {
      const key = signedKeys.at(-1);
      if (!key) {
        throw new Error("Expected a signed browser upload key");
      }
      staged.set(key, Buffer.from(content, "utf8"));
      return key;
    },
    has(key: string) {
      return staged.has(key);
    },
  };
}

function fileCreateBody(pageTargetId: string) {
  return {
    kind: "input" as const,
    title: "Upload note",
    reason: "Choose or clear the note file on this form",
    callbackPrompt: "Continue after upload",
    pageTargetId,
    fields: [
      {
        key: "document",
        label: "Document",
        fieldKind: "file" as const,
        required: false,
        backendNodeId: FILE_NODE_ID,
      },
    ],
  };
}

function requireFileFingerprint(
  preflight: Awaited<
    ReturnType<ReturnType<typeof userActionsClient>["preflight"]>
  >,
): string {
  if (preflight.status !== 200) {
    throw new Error("Expected 200 preflight response");
  }
  const fingerprint = preflight.body.fields[0]?.control.fileSetFingerprint;
  if (!fingerprint) {
    throw new Error("Expected fileSetFingerprint on preflight response");
  }
  return fingerprint;
}

async function setupOwnedFileBrowser(
  options: { readonly initialFiles?: readonly ObservedFile[] } = {},
) {
  mockNow(START);
  onTestFinished(() => {
    clearMockNow();
  });

  const { owned, start, provider } = await browserFixtures.fixture();
  const cdp = installFileInputCommands(provider, options);
  const storage = installStagedFileStorage();
  const chat = await start();
  const opened = await browserFixtures.open(chat);
  const window = requireActiveWindow(opened);
  const target = findWindowTarget(provider, window.primaryWindowId);
  target.url = "https://upload.example.test/form";
  const runHeaders = {
    authorization: `Bearer ${okouTokenFromExecution(chat.execution)}`,
  };

  async function createFileAction() {
    const created = await accept(
      userActionsClient().create({
        headers: runHeaders,
        body: fileCreateBody(target.targetId),
      }),
      [201],
    );
    return created.body.action.requestToken;
  }

  async function preflightFileAction(requestToken: string) {
    return await accept(
      userActionsClient().preflight({
        headers: signIn(owned.actor),
        params: { requestToken },
        body: {},
      }),
      [200],
    );
  }

  return {
    owned,
    provider,
    cdp,
    storage,
    chat,
    opened,
    window,
    target,
    runHeaders,
    createFileAction,
    preflightFileAction,
  };
}

async function assertForeignUserActionIsolation(
  makeForeignCaller: (owner: ApiTestUser) => ApiTestUser,
) {
  const { owned, createFileAction, preflightFileAction } =
    await setupOwnedFileBrowser();
  const requestToken = await createFileAction();
  const observedFingerprint = requireFileFingerprint(
    await preflightFileAction(requestToken),
  );

  const foreignHeaders = signIn(makeForeignCaller(owned.actor));
  const [
    foreignGet,
    foreignPreflight,
    foreignApply,
    foreignCancel,
    foreignPrep,
  ] = await Promise.all([
    accept(
      userActionsClient().get({
        headers: foreignHeaders,
        params: { requestToken },
      }),
      [404],
    ),
    accept(
      userActionsClient().preflight({
        headers: foreignHeaders,
        params: { requestToken },
        body: {},
      }),
      [404],
    ),
    accept(
      userActionsClient().apply({
        headers: foreignHeaders,
        params: { requestToken },
        body: {
          values: [
            {
              key: "document",
              observedFingerprint,
              operation: "replace",
              files: [NOTE_FILE],
            },
          ],
        },
      }),
      [404],
    ),
    accept(
      userActionsClient().cancel({
        headers: foreignHeaders,
        params: { requestToken },
        body: {},
      }),
      [404],
    ),
    accept(
      userActionsClient().prepareFileUpload({
        headers: foreignHeaders,
        params: { requestToken },
        body: { key: "document", index: 0, size: NOTE_FILE.size },
      }),
      [404],
    ),
  ]);

  expect(foreignGet.body.error.code).toBe("BROWSER_USER_ACTION_NOT_FOUND");
  expect(foreignPreflight.body.error.code).toBe(
    "BROWSER_USER_ACTION_NOT_FOUND",
  );
  expect(foreignApply.body.error.code).toBe("BROWSER_USER_ACTION_NOT_FOUND");
  expect(foreignCancel.body.error.code).toBe("BROWSER_USER_ACTION_NOT_FOUND");
  expect(foreignPrep.body.error.code).toBe("BROWSER_USER_ACTION_NOT_FOUND");

  const ownerHeaders = signIn(owned.actor);
  const ownerRead = await accept(
    userActionsClient().get({
      headers: ownerHeaders,
      params: { requestToken },
    }),
    [200],
  );
  expect(ownerRead.body.state).toBe("pending");

  const ownerPreflight = await accept(
    userActionsClient().preflight({
      headers: ownerHeaders,
      params: { requestToken },
      body: {},
    }),
    [200],
  );
  expect(ownerPreflight.body.state).toBe("pending");

  const ownerCancel = await accept(
    userActionsClient().cancel({
      headers: ownerHeaders,
      params: { requestToken },
      body: {},
    }),
    [200],
  );
  expect(ownerCancel.body.state).toBe("cancelled");

  const finalRead = await accept(
    userActionsClient().get({
      headers: ownerHeaders,
      params: { requestToken },
    }),
    [200],
  );
  return finalRead.body.state;
}

async function assertForeignBrowserRouteIsolation(
  makeForeignCaller: (owner: ApiTestUser) => ApiTestUser,
) {
  mockNow(START);
  onTestFinished(() => {
    clearMockNow();
  });

  const { owned, start } = await browserFixtures.fixture();
  const chat = await start();
  await browserFixtures.open(chat);

  const initialRead = await browserFixtures.view(chat);
  const window = requireActiveWindow(initialRead);
  const leased = await browserFixtures.renew(chat);
  const initialExpiry = leased.idleExpiresAt;

  mockNow(START + MINUTE);
  const foreignHeaders = signIn(makeForeignCaller(owned.actor));
  const [foreignGet, foreignLease, foreignResize] = await Promise.all([
    accept(
      browserClient().get({
        headers: foreignHeaders,
        params: { threadId: chat.threadId },
      }),
      [404],
    ),
    accept(
      browserClient().leaseByThread({
        headers: foreignHeaders,
        params: { threadId: chat.threadId },
        body: {},
      }),
      [404],
    ),
    accept(
      browserClient().resizeByThread({
        headers: foreignHeaders,
        params: { threadId: chat.threadId },
        body: { aspectRatio: 2 },
      }),
      [404],
    ),
  ]);

  expect(foreignGet.body.error.code).toBe("BROWSER_NOT_FOUND");
  expect(foreignLease.body.error.code).toBe("BROWSER_NOT_FOUND");
  expect(foreignResize.body.error.code).toBe("BROWSER_NOT_FOUND");

  signIn(owned.actor);
  const ownerMidRead = await browserFixtures.view(chat);
  expect(requireActiveWindow(ownerMidRead)).toStrictEqual(window);
  expect(ownerMidRead.idleExpiresAt).toBe(initialExpiry);

  mockNow(START + 2 * MINUTE);
  const ownerRenewed = await browserFixtures.renew(chat);
  const expectedNewExpiry = isoAt(START + 12 * MINUTE);
  expect(ownerRenewed.idleExpiresAt).toBe(expectedNewExpiry);

  const ownerResized = await accept(
    browserClient().resizeByThread({
      headers: signIn(owned.actor),
      params: { threadId: chat.threadId },
      body: { aspectRatio: 2 },
    }),
    [200],
  );
  expect(requireActiveWindow(ownerResized.body.browser)).toStrictEqual(window);

  const ownerFinalRead = await browserFixtures.view(chat);
  expect(requireActiveWindow(ownerFinalRead)).toStrictEqual(window);
  return {
    actualExpiry: ownerFinalRead.idleExpiresAt,
    expectedExpiry: expectedNewExpiry,
  };
}

async function setupSavedCloudBrowserPreference(defaultEnabled: boolean) {
  mockNow(START);
  onTestFinished(() => {
    clearMockNow();
  });

  const owned = await publicChatActor(context, { clockTime: START });
  await accept(
    userPreferencesClient().update({
      headers: signIn(owned.actor),
      body: { cloudBrowserEnabledByDefault: defaultEnabled },
    }),
    [200],
  );
  return owned;
}

async function setupBrowserAuthorizationScenario() {
  mockNow(START);
  onTestFinished(() => {
    clearMockNow();
  });

  const owned = await publicChatActor(context, { clockTime: START });
  const launched = await owned.run(async () => {
    const sent = await chatApi.sendAndLaunch(owned.actor, {
      model: owned.model,
      prompt: "Check cloud browser authorization",
      cloudBrowserEnabled: false,
    });
    const execution = await owned.executionInput(sent.runId);
    return { ...sent, execution };
  });
  const created = await accept(
    authorizationClient().create({
      headers: bearerHeaders(launched.execution.sandboxToken),
      body: {},
    }),
    [200],
  );
  const requestToken = extractAuthorizationToken(created.body.authorizationUrl);
  return { owned, launched, created: created.body, requestToken };
}

async function assertForeignAuthorizationIsolation(
  makeForeignCaller: (owner: ApiTestUser) => ApiTestUser,
) {
  const { owned, launched, created, requestToken } =
    await setupBrowserAuthorizationScenario();

  const foreignHeaders = signIn(makeForeignCaller(owned.actor));
  const [foreignGet, foreignApply] = await Promise.all([
    accept(
      authorizationClient().get({
        headers: foreignHeaders,
        params: { requestToken },
      }),
      [404],
    ),
    accept(
      authorizationClient().apply({
        headers: foreignHeaders,
        params: { requestToken },
        body: {},
      }),
      [404],
    ),
  ]);

  expect(foreignGet.body.error.code).toBe("NOT_FOUND");
  expect(foreignApply.body.error.code).toBe("NOT_FOUND");

  const ownerRead = await accept(
    authorizationClient().get({
      headers: signIn(owned.actor),
      params: { requestToken },
    }),
    [200],
  );
  expect(ownerRead.body).toMatchObject({
    chatThreadId: launched.threadId,
    expiresAt: created.expiresAt,
    completedAt: null,
    cloudBrowserEnabled: false,
  });

  const metadata = await chatApi.readThreadMetadata(
    owned.actor,
    launched.threadId,
  );
  expect(metadata.cloudBrowserEnabled).toBeFalsy();

  const events = await listThreadEvents(owned.actor);
  return events.filter((event) => {
    return (
      event.kind === "computer_use_host_updated" &&
      event.chatThreadId === launched.threadId
    );
  });
}

function browserUserActionChangedCount(threadId: string): number {
  return context.mocks.ably.publish.mock.calls.filter((call) => {
    return call[0] === `browserUserActionChanged:${threadId}`;
  }).length;
}

describe("Browser user-action, preference, isolation, and authorization routes", () => {
  it(
    "browser-002 keeps all native input operations within the request owner for another user",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const finalState = await assertForeignUserActionIsolation((owner) => {
        return bddApi.user({ orgId: owner.orgId });
      });
      expect(finalState).toBe("cancelled");
    },
  );

  it(
    "browser-003 keeps all native input operations within the request owner for another organization",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const finalState = await assertForeignUserActionIsolation((owner) => {
        return { ...owner, orgId: `org_${randomUUID()}` };
      });
      expect(finalState).toBe("cancelled");
    },
  );

  it(
    "browser-009 preserves stale and cancelled native file requests after their target disappears",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, cdp, createFileAction, preflightFileAction } =
        await setupOwnedFileBrowser();
      const token1 = await createFileAction();
      const firstPreflight = await preflightFileAction(token1);
      expect(firstPreflight.body.state).toBe("pending");

      cdp.setNodeMissing(true);
      const ownerHeaders = signIn(owned.actor);
      const stalePreflight = await accept(
        userActionsClient().preflight({
          headers: ownerHeaders,
          params: { requestToken: token1 },
          body: {},
        }),
        [200],
      );
      expect(stalePreflight.body.state).toBe("stale");

      const staleRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken: token1 },
        }),
        [200],
      );
      expect(staleRead.body.state).toBe("stale");

      const [repeatPreflight, repeatCancel] = await Promise.all([
        accept(
          userActionsClient().preflight({
            headers: ownerHeaders,
            params: { requestToken: token1 },
            body: {},
          }),
          [409],
        ),
        accept(
          userActionsClient().cancel({
            headers: ownerHeaders,
            params: { requestToken: token1 },
            body: {},
          }),
          [409],
        ),
      ]);
      expect(repeatPreflight.body.error.code).toBe(
        "BROWSER_USER_ACTION_CONFLICT",
      );
      expect(repeatCancel.body.error.code).toBe("BROWSER_USER_ACTION_CONFLICT");

      const stillStale = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken: token1 },
        }),
        [200],
      );
      expect(stillStale.body.state).toBe("stale");

      cdp.setNodeMissing(false);
      const token2 = await createFileAction();
      const cancelled = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken: token2 },
          body: {},
        }),
        [200],
      );
      expect(cancelled.body.state).toBe("cancelled");

      cdp.setNodeMissing(true);
      const cancelledPreflight = await accept(
        userActionsClient().preflight({
          headers: ownerHeaders,
          params: { requestToken: token2 },
          body: {},
        }),
        [409],
      );
      expect(cancelledPreflight.body.error.code).toBe(
        "BROWSER_USER_ACTION_CONFLICT",
      );

      const cancelledRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken: token2 },
        }),
        [200],
      );
      expect(cancelledRead.body.state).toBe("cancelled");
    },
  );

  it(
    "browser-010 rejects resubmitting succeeded native file actions after upload cleanup",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, storage, createFileAction, preflightFileAction } =
        await setupOwnedFileBrowser();
      const requestToken = await createFileAction();
      const observedFingerprint = requireFileFingerprint(
        await preflightFileAction(requestToken),
      );
      const ownerHeaders = signIn(owned.actor);

      await accept(
        userActionsClient().prepareFileUpload({
          headers: ownerHeaders,
          params: { requestToken },
          body: { key: "document", index: 0, size: NOTE_FILE.size },
        }),
        [200],
      );
      const stagedKey = storage.stageLast(NOTE_FILE_CONTENT);

      const applyBody = {
        values: [
          {
            key: "document",
            observedFingerprint,
            operation: "replace" as const,
            files: [NOTE_FILE],
          },
        ],
      };

      const applied = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: applyBody,
        }),
        [200],
      );
      expect(applied.body.state).toBe("succeeded");
      expect(storage.has(stagedKey)).toBeFalsy();

      const retried = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: applyBody,
        }),
        [409],
      );
      expect(retried.body.error.code).toBe("BROWSER_USER_ACTION_CONFLICT");

      const finalRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(finalRead.body.state).toBe("succeeded");
    },
  );

  it(
    "browser-011 rejects resubmitting cancelled native file actions after upload cleanup",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, storage, createFileAction, preflightFileAction } =
        await setupOwnedFileBrowser();
      const requestToken = await createFileAction();
      const observedFingerprint = requireFileFingerprint(
        await preflightFileAction(requestToken),
      );
      const ownerHeaders = signIn(owned.actor);

      await accept(
        userActionsClient().prepareFileUpload({
          headers: ownerHeaders,
          params: { requestToken },
          body: { key: "document", index: 0, size: NOTE_FILE.size },
        }),
        [200],
      );
      const stagedKey = storage.stageLast(NOTE_FILE_CONTENT);

      const cancelled = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [200],
      );
      expect(cancelled.body.state).toBe("cancelled");
      expect(storage.has(stagedKey)).toBeFalsy();

      const applied = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {
            values: [
              {
                key: "document",
                observedFingerprint,
                operation: "replace",
                files: [NOTE_FILE],
              },
            ],
          },
        }),
        [409],
      );
      expect(applied.body.error.code).toBe("BROWSER_USER_ACTION_CONFLICT");

      const finalRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(finalRead.body.state).toBe("cancelled");
    },
  );

  it(
    "browser-016 expires pending native file actions at the idle deadline +1ms",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, chat, createFileAction, preflightFileAction } =
        await setupOwnedFileBrowser();
      const requestToken = await createFileAction();
      const observedFingerprint = requireFileFingerprint(
        await preflightFileAction(requestToken),
      );

      const leased = await browserFixtures.renew(chat);
      if (!leased.idleExpiresAt) {
        throw new Error("Expected idleExpiresAt on leased browser");
      }
      const deadlineMs = Date.parse(leased.idleExpiresAt);
      const ownerHeaders = signIn(owned.actor);

      mockNow(deadlineMs - 1);
      const beforeDeadline = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(beforeDeadline.body.state).toBe("pending");

      await flushWaitUntilForTest();
      context.mocks.ably.publish.mockClear();

      mockNow(deadlineMs + 1);
      const expiredGet = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [410],
      );
      const expiredPrepare = await accept(
        userActionsClient().prepareFileUpload({
          headers: ownerHeaders,
          params: { requestToken },
          body: { key: "document", index: 0, size: NOTE_FILE.size },
        }),
        [410],
      );
      const expiredPreflight = await accept(
        userActionsClient().preflight({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [410],
      );
      const expiredApply = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {
            values: [
              {
                key: "document",
                observedFingerprint,
                operation: "clear",
                files: [],
              },
            ],
          },
        }),
        [410],
      );
      const expiredCancel = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [410],
      );
      await flushWaitUntilForTest();

      expect(expiredGet.body.error.code).toBe("BROWSER_USER_ACTION_EXPIRED");
      expect(expiredPrepare.body.error.code).toBe(
        "BROWSER_USER_ACTION_EXPIRED",
      );
      expect(expiredPreflight.body.error.code).toBe(
        "BROWSER_USER_ACTION_EXPIRED",
      );
      expect(expiredApply.body.error.code).toBe("BROWSER_USER_ACTION_EXPIRED");
      expect(expiredCancel.body.error.code).toBe("BROWSER_USER_ACTION_EXPIRED");
      expect(browserUserActionChangedCount(chat.threadId)).toBeGreaterThan(0);

      mockNow(START);
      const restoredRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(restoredRead.body.state).toBe("pending");

      const cancelled = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [200],
      );
      expect(cancelled.body.state).toBe("cancelled");

      mockNow(deadlineMs + 1);
      const readAfterExpiry = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(readAfterExpiry.body.state).toBe("cancelled");
    },
  );

  it(
    "browser-017 keeps native file cancellation idempotent after the browser lease expires",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, chat, createFileAction } = await setupOwnedFileBrowser();
      const token1 = await createFileAction();
      const token2 = await createFileAction();
      const leased = await browserFixtures.renew(chat);
      if (!leased.idleExpiresAt) {
        throw new Error("Expected idleExpiresAt on leased browser");
      }
      const deadlineMs = Date.parse(leased.idleExpiresAt);
      const ownerHeaders = signIn(owned.actor);

      const firstCancel = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken: token1 },
          body: {},
        }),
        [200],
      );
      expect(firstCancel.body.state).toBe("cancelled");

      mockNow(deadlineMs + 1);
      const secondCancel = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken: token2 },
          body: {},
        }),
        [410],
      );
      expect(secondCancel.body.error.code).toBe("BROWSER_USER_ACTION_EXPIRED");

      const repeatFirstCancel = await accept(
        userActionsClient().cancel({
          headers: ownerHeaders,
          params: { requestToken: token1 },
          body: {},
        }),
        [200],
      );
      expect(repeatFirstCancel.body).toStrictEqual(firstCancel.body);

      const firstPreflight = await accept(
        userActionsClient().preflight({
          headers: ownerHeaders,
          params: { requestToken: token1 },
          body: {},
        }),
        [409],
      );
      expect(firstPreflight.body.error.code).toBe(
        "BROWSER_USER_ACTION_CONFLICT",
      );

      const firstRead = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken: token1 },
        }),
        [200],
      );
      expect(firstRead.body.state).toBe("cancelled");
    },
  );

  it(
    "browser-020 can create native input after preparation rejects HTTP 503",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, provider, target, runHeaders, preflightFileAction } =
        await setupOwnedFileBrowser();

      let failProviderRead = true;
      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, () => {
          if (!failProviderRead) {
            return undefined;
          }
          return HttpResponse.json(
            { detail: "Browser provider temporarily unavailable" },
            { status: 503 },
          );
        }),
        ...provider.handlers,
      );

      const failedCreate = await accept(
        userActionsClient().create({
          headers: runHeaders,
          body: fileCreateBody(target.targetId),
        }),
        [502],
      );
      expect(failedCreate.body.error.code).toBe("BROWSER_USE_ERROR");

      failProviderRead = false;
      const recoveredCreate = await accept(
        userActionsClient().create({
          headers: runHeaders,
          body: fileCreateBody(target.targetId),
        }),
        [201],
      );
      const requestToken = recoveredCreate.body.action.requestToken;

      const ownerHeaders = signIn(owned.actor);
      const readPending = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(readPending.body.state).toBe("pending");
      expect(readPending.body.callbackDelivered).toBeFalsy();

      const observedFingerprint = requireFileFingerprint(
        await preflightFileAction(requestToken),
      );
      const cleared = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {
            values: [
              {
                key: "document",
                observedFingerprint,
                operation: "clear",
                files: [],
              },
            ],
          },
        }),
        [200],
      );
      expect(cleared.body.state).toBe("succeeded");
    },
  );

  it(
    "browser-021 can create native input after preparation rejects inactive provider",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, provider, target, runHeaders, preflightFileAction } =
        await setupOwnedFileBrowser();

      let reportStopped = true;
      server.use(
        http.get(`${PROVIDER_URL}/browsers/:id`, ({ params }) => {
          if (!reportStopped) {
            return undefined;
          }
          return HttpResponse.json({
            id: String(params.id),
            status: "stopped",
            startedAt: isoAt(START),
            timeoutAt: isoAt(START + 240 * MINUTE),
            finishedAt: isoAt(START),
            liveUrl: null,
            cdpUrl: null,
          });
        }),
        ...provider.handlers,
      );

      const failedCreate = await accept(
        userActionsClient().create({
          headers: runHeaders,
          body: fileCreateBody(target.targetId),
        }),
        [409],
      );
      expect(failedCreate.body.error.code).toBe(
        "BROWSER_USER_ACTION_BROWSER_NOT_LIVE",
      );

      reportStopped = false;
      const recoveredCreate = await accept(
        userActionsClient().create({
          headers: runHeaders,
          body: fileCreateBody(target.targetId),
        }),
        [201],
      );
      const requestToken = recoveredCreate.body.action.requestToken;

      const ownerHeaders = signIn(owned.actor);
      const readPending = await accept(
        userActionsClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(readPending.body.state).toBe("pending");
      expect(readPending.body.callbackDelivered).toBeFalsy();

      const observedFingerprint = requireFileFingerprint(
        await preflightFileAction(requestToken),
      );
      const cleared = await accept(
        userActionsClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {
            values: [
              {
                key: "document",
                observedFingerprint,
                operation: "clear",
                files: [],
              },
            ],
          },
        }),
        [200],
      );
      expect(cleared.body.state).toBe("succeeded");
    },
  );

  it(
    "browser-064 keeps Browser reads, leases and resizing within the owner for another user",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const result = await assertForeignBrowserRouteIsolation((owner) => {
        return bddApi.user({ orgId: owner.orgId });
      });
      expect(result.actualExpiry).toBe(result.expectedExpiry);
    },
  );

  it(
    "browser-065 keeps Browser reads, leases and resizing within the owner for another organization",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const result = await assertForeignBrowserRouteIsolation((owner) => {
        return { ...owner, orgId: `org_${randomUUID()}` };
      });
      expect(result.actualExpiry).toBe(result.expectedExpiry);
    },
  );

  it(
    "browser-066 applies the saved cloud browser preference (true) to a new chat and its run permissions",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await setupSavedCloudBrowserPreference(true);
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Open a new chat using saved browser preference",
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, execution };
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeTruthy();

      const browserRead = await accept(
        browserClient().get({
          headers: bearerHeaders(okouTokenFromExecution(launched.execution)),
          params: { threadId: launched.threadId },
        }),
        [404],
      );
      expect(browserRead.body.error.code).toBe("BROWSER_NOT_FOUND");
    },
  );

  it(
    "browser-067 applies the saved cloud browser preference (false) to a new chat and its run permissions",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await setupSavedCloudBrowserPreference(false);
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Open a new chat with browser preference off",
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, execution };
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeFalsy();

      const browserRead = await accept(
        browserClient().get({
          headers: bearerHeaders(okouTokenFromExecution(launched.execution)),
          params: { threadId: launched.threadId },
        }),
        [403],
      );
      expect(browserRead.body.error.code).toBe("FORBIDDEN");
    },
  );

  it(
    "browser-068 honors an explicit cloud browser selection over saved Chat preferences",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await setupSavedCloudBrowserPreference(false);
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Explicitly enable cloud browser",
          cloudBrowserEnabled: true,
        });
        await owned.executionInput(sent.runId);
        return sent;
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeTruthy();
      expect(metadata.computerUseHostId).toBeNull();

      const cancelled = await runsApi.requestCancelRun(
        owned.actor,
        launched.runId,
        [200],
      );
      expect(cancelled.status).toBe(200);
    },
  );

  it(
    "browser-069 honors an explicit disabled selection over saved Chat preferences",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await setupSavedCloudBrowserPreference(true);
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Explicitly disable cloud browser",
          cloudBrowserEnabled: false,
        });
        await owned.executionInput(sent.runId);
        return sent;
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeFalsy();
      expect(metadata.computerUseHostId).toBeNull();

      const cancelled = await runsApi.requestCancelRun(
        owned.actor,
        launched.runId,
        [200],
      );
      expect(cancelled.status).toBe(200);
    },
  );

  it(
    "browser-070 honors an explicit no computer selection over saved Chat preferences",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await setupSavedCloudBrowserPreference(true);
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Explicitly select no computer",
          computerUseHostId: null,
        });
        await owned.executionInput(sent.runId);
        return sent;
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeFalsy();
      expect(metadata.computerUseHostId).toBeNull();

      const cancelled = await runsApi.requestCancelRun(
        owned.actor,
        launched.runId,
        [200],
      );
      expect(cancelled.status).toBe(200);
    },
  );

  it(
    "browser-071 honors an explicit computer use selection over saved Chat preferences",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const hosts = createPublicComputerUseHosts(context);
      const owned = await publicChatActor(context, {
        clockTime: START,
        beforeWorkspaceCleanup: async () => {
          await hosts.cleanup();
        },
      });
      await disableRemoteDevices(owned.actor);
      await accept(
        userPreferencesClient().update({
          headers: signIn(owned.actor),
          body: { cloudBrowserEnabledByDefault: true },
        }),
        [200],
      );
      const host = await hosts.start(owned.actor, owned.run, {
        appVersion: "0.54.0",
      });

      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Explicitly select desktop computer use host",
          computerUseHostId: host.hostId,
        });
        await owned.executionInput(sent.runId);
        return sent;
      });

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeFalsy();
      expect(metadata.computerUseHostId).toBe(host.hostId);

      const cancelled = await runsApi.requestCancelRun(
        owned.actor,
        launched.runId,
        [200],
      );
      expect(cancelled.status).toBe(200);
    },
  );

  it(
    "browser-072 keeps managed browser access off when the user explicitly disables it",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const owned = await publicChatActor(context, { clockTime: START });
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Do not use managed browser",
          cloudBrowserEnabled: false,
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, execution };
      });

      const prompt = launched.execution.appendSystemPrompt ?? "";
      expect(prompt).toContain(
        "Okou Browser is currently off for this chat thread",
      );
      expect(prompt).not.toContain("Browser user input priority");
      expect(prompt).not.toContain("okou browser input-request");
      expect(prompt).not.toContain("Browser tab continuity");
      expect(prompt).not.toContain("Browser shared profile");

      const deniedUse = await accept(
        browserClient().use({
          headers: bearerHeaders(okouTokenFromExecution(launched.execution)),
          body: {},
        }),
        [403],
      );
      expect(deniedUse.body.error.code).toBe("FORBIDDEN");
    },
  );

  it(
    "browser-075 disables cloud browser when a computer host is selected",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      onTestFinished(() => {
        clearMockNow();
      });

      const hosts = createPublicComputerUseHosts(context);
      const owned = await publicChatActor(context, {
        clockTime: START,
        optionalEnvironmentNames: ["OKOU_BROWSER_USE_API_KEY"],
        beforeWorkspaceCleanup: async () => {
          await hosts.cleanup();
        },
      });
      await disableRemoteDevices(owned.actor);
      const host = await hosts.start(owned.actor, owned.run, {
        appVersion: "0.54.0",
      });
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Start with cloud browser then switch to desktop host",
          cloudBrowserEnabled: true,
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, execution };
      });

      const updatedHost = await chatApi.requestUpdateThreadComputerUseHost(
        owned.actor,
        launched.threadId,
        host.hostId,
        [204],
      );
      expect(updatedHost.status).toBe(204);

      const deniedUse = await accept(
        browserClient().use({
          headers: bearerHeaders(okouTokenFromExecution(launched.execution)),
          body: {},
        }),
        [403],
      );
      expect(deniedUse.body.error.code).toBe("BROWSER_AUTHORIZATION_REQUIRED");
      expect(deniedUse.body.error.message).toBe(
        "Cloud browser is not enabled for this chat thread",
      );
    },
  );

  it(
    "browser-076 uses the configured app URL for browser authorization from run tokens",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockNow(START);
      const previousAppUrl = env("APP_URL");
      mockEnv("APP_URL", "https://app.okou.ai");
      onTestFinished(() => {
        mockEnv("APP_URL", previousAppUrl);
        clearMockNow();
      });

      const owned = await publicChatActor(context, { clockTime: START });
      const launched = await owned.run(async () => {
        const sent = await chatApi.sendAndLaunch(owned.actor, {
          model: owned.model,
          prompt: "Request cloud browser authorization",
          cloudBrowserEnabled: false,
        });
        const execution = await owned.executionInput(sent.runId);
        return { ...sent, execution };
      });

      const sandboxCreated = await accept(
        authorizationClient().create({
          headers: bearerHeaders(launched.execution.sandboxToken),
          body: {},
        }),
        [200],
      );
      const okouCreated = await accept(
        authorizationClient("https://api.okou.ai").create({
          headers: bearerHeaders(okouTokenFromExecution(launched.execution)),
          body: {},
        }),
        [200],
      );

      for (const created of [sandboxCreated.body, okouCreated.body]) {
        const url = new URL(created.authorizationUrl);
        expect(url.origin).toBe("https://app.okou.ai");
        expect(
          extractAuthorizationToken(created.authorizationUrl).startsWith(
            "vm0_browser_authorization_request_",
          ),
        ).toBeTruthy();
      }

      const requestToken = extractAuthorizationToken(
        sandboxCreated.body.authorizationUrl,
      );
      const ownerHeaders = signIn(owned.actor);
      const beforeApply = await accept(
        authorizationClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(beforeApply.body).toMatchObject({
        chatThreadId: launched.threadId,
        completedAt: null,
        cloudBrowserEnabled: false,
      });

      const applied = await accept(
        authorizationClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [200],
      );
      expect(applied.body).toStrictEqual({
        ok: true,
        cloudBrowserEnabled: true,
      });

      const afterApply = await accept(
        authorizationClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(afterApply.body).toStrictEqual({
        id: beforeApply.body.id,
        chatThreadId: launched.threadId,
        expiresAt: beforeApply.body.expiresAt,
        completedAt: isoAt(START),
        cloudBrowserEnabled: true,
      });

      const events = await listThreadEvents(owned.actor);
      expect(events).toContainEqual(
        expect.objectContaining({
          kind: "computer_use_host_updated",
          chatThreadId: launched.threadId,
          computerUseHostId: null,
          cloudBrowserEnabled: true,
        }),
      );
    },
  );

  it(
    "browser-077 does not disclose or apply browser authorization for another user",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const updates = await assertForeignAuthorizationIsolation((owner) => {
        return bddApi.user({ orgId: owner.orgId });
      });
      expect(updates).toStrictEqual([]);
    },
  );

  it(
    "browser-078 does not disclose or apply browser authorization for another organization",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const updates = await assertForeignAuthorizationIsolation((owner) => {
        return { ...owner, orgId: `org_${randomUUID()}` };
      });
      expect(updates).toStrictEqual([]);
    },
  );

  it(
    "browser-079 expires pending browser authorization at the inclusive one-hour boundary",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, launched, created, requestToken } =
        await setupBrowserAuthorizationScenario();
      expect(created.expiresAt).toBe(isoAt(START + HOUR));

      const ownerHeaders = signIn(owned.actor);
      mockNow(START + HOUR - 1);
      const beforeBoundary = await accept(
        authorizationClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(beforeBoundary.body).toMatchObject({
        chatThreadId: launched.threadId,
        completedAt: null,
        cloudBrowserEnabled: false,
      });

      mockNow(START + HOUR);
      const [expiredRead, expiredApply] = await Promise.all([
        accept(
          authorizationClient().get({
            headers: ownerHeaders,
            params: { requestToken },
          }),
          [410],
        ),
        accept(
          authorizationClient().apply({
            headers: ownerHeaders,
            params: { requestToken },
            body: {},
          }),
          [410],
        ),
      ]);
      expect(expiredRead.body.error.code).toBe("GONE");
      expect(expiredApply.body.error.code).toBe("GONE");

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.cloudBrowserEnabled).toBeFalsy();

      const events = await listThreadEvents(owned.actor);
      const updates = events.filter((event) => {
        return (
          event.kind === "computer_use_host_updated" &&
          event.chatThreadId === launched.threadId
        );
      });
      expect(updates).toStrictEqual([]);
    },
  );

  it(
    "browser-080 preserves completion and ordered events when browser authorization is applied again",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { owned, launched, requestToken } =
        await setupBrowserAuthorizationScenario();
      const ownerHeaders = signIn(owned.actor);

      mockNow(START + MINUTE);
      const firstApply = await accept(
        authorizationClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [200],
      );
      expect(firstApply.body).toStrictEqual({
        ok: true,
        cloudBrowserEnabled: true,
      });
      const firstRead = await accept(
        authorizationClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(firstRead.body.completedAt).toBe(isoAt(START + MINUTE));
      expect(firstRead.body.cloudBrowserEnabled).toBeTruthy();

      mockNow(START + 2 * MINUTE);
      const secondApply = await accept(
        authorizationClient().apply({
          headers: ownerHeaders,
          params: { requestToken },
          body: {},
        }),
        [200],
      );
      expect(secondApply.body).toStrictEqual({
        ok: true,
        cloudBrowserEnabled: true,
      });
      const secondRead = await accept(
        authorizationClient().get({
          headers: ownerHeaders,
          params: { requestToken },
        }),
        [200],
      );
      expect(secondRead.body.completedAt).toBe(isoAt(START + 2 * MINUTE));
      expect(secondRead.body.cloudBrowserEnabled).toBeTruthy();

      const metadata = await chatApi.readThreadMetadata(
        owned.actor,
        launched.threadId,
      );
      expect(metadata.computerUseHostId).toBeNull();
      expect(metadata.cloudBrowserEnabled).toBeTruthy();

      const beforeExpiryEvents = await listThreadEvents(owned.actor);
      const updatesBeforeExpiry = beforeExpiryEvents.filter((event) => {
        return (
          event.kind === "computer_use_host_updated" &&
          event.chatThreadId === launched.threadId
        );
      });
      expect(updatesBeforeExpiry).toHaveLength(2);
      expect(updatesBeforeExpiry[0]?.seqId).toBeLessThan(
        updatesBeforeExpiry[1]?.seqId ?? -1,
      );
      expect(updatesBeforeExpiry[0]).toMatchObject({
        computerUseHostId: null,
        cloudBrowserEnabled: true,
        createdAt: isoAt(START + MINUTE),
      });
      expect(updatesBeforeExpiry[1]).toMatchObject({
        computerUseHostId: null,
        cloudBrowserEnabled: true,
        createdAt: isoAt(START + 2 * MINUTE),
      });

      mockNow(START + HOUR);
      const [expiredRead, expiredApply] = await Promise.all([
        accept(
          authorizationClient().get({
            headers: ownerHeaders,
            params: { requestToken },
          }),
          [410],
        ),
        accept(
          authorizationClient().apply({
            headers: ownerHeaders,
            params: { requestToken },
            body: {},
          }),
          [410],
        ),
      ]);
      expect(expiredRead.body.error.code).toBe("GONE");
      expect(expiredApply.body.error.code).toBe("GONE");

      const afterExpiryEvents = await listThreadEvents(owned.actor);
      const updatesAfterExpiry = afterExpiryEvents.filter((event) => {
        return (
          event.kind === "computer_use_host_updated" &&
          event.chatThreadId === launched.threadId
        );
      });
      expect(updatesAfterExpiry).toStrictEqual(updatesBeforeExpiry);
    },
  );
});
