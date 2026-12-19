import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  orgContract,
  orgDeleteContract,
} from "@okouai/api-contracts/contracts/org-routes";
import {
  buildElicitationActionUrl,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../__tests__/page-helper.ts";
import {
  installWebKitMessageHandler,
  installWebMessageBridge,
  sampleNativeSession,
} from "../../lib/__tests__/native-web-bridge-test-helpers.ts";
import type { NativeWebSessionData } from "../../lib/native-web-bridge.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";
import { arrangeNativePage } from "../browser-session/__tests__/browser-native-page-fixture.ts";
import { mockAuthorizationCallbackThread } from "../okou-page/__tests__/authorization-callback-test-helpers.ts";
import {
  findEnabledButton,
  RUN_THREAD_ID,
} from "../okou-page/__tests__/chat-run-test-fixtures.ts";

const context = testContext();
const ORIGIN = "https://app.okou.ai";

interface NativeBridgeMessage {
  readonly id?: string;
  readonly type: string;
  readonly forceRefresh?: boolean;
  readonly organizationId?: string;
  readonly reason?: string;
}

interface NativeHostOptions {
  readonly transport: "webMessage" | "webKit";
  readonly session?: NativeWebSessionData;
  readonly sessionError?: string;
  readonly tokenForRequest?: (request: NativeBridgeMessage) => string | null;
  readonly reverify?: () => boolean;
}

function installNativeHost(options: NativeHostOptions): {
  readonly requests: NativeBridgeMessage[];
  readonly notifications: NativeBridgeMessage[];
} {
  const requests: NativeBridgeMessage[] = [];
  const notifications: NativeBridgeMessage[] = [];

  const handleMessage = (
    message: NativeBridgeMessage,
  ):
    | { readonly ok: true; readonly data: unknown }
    | { readonly ok: false; readonly error: string }
    | null => {
    if (message.type === "close" || message.type === "workspaceUpdated") {
      notifications.push(message);
      return null;
    }
    requests.push(message);
    if (message.type === "getSession") {
      return options.sessionError
        ? { ok: false, error: options.sessionError }
        : { ok: true, data: options.session ?? sampleNativeSession() };
    }
    if (message.type === "getToken") {
      const token = options.tokenForRequest
        ? options.tokenForRequest(message)
        : "native-bearer-token";
      return { ok: true, data: { token } };
    }
    if (message.type === "reverify") {
      return {
        ok: true,
        data: { verified: options.reverify ? options.reverify() : true },
      };
    }
    return { ok: false, error: `Unsupported type: ${message.type}` };
  };

  if (options.transport === "webMessage") {
    const host = installWebMessageBridge(context.signal, (parsed) => {
      const message = parsed as unknown as NativeBridgeMessage;
      const reply = handleMessage(message);
      if (!reply || !message.id) {
        return;
      }
      queueMicrotask(() => {
        host.emitJson({ id: message.id, ...reply });
      });
    });
  } else {
    installWebKitMessageHandler(context.signal, (raw) => {
      const message = raw as NativeBridgeMessage;
      const reply = handleMessage(message);
      return Promise.resolve(reply ? { id: message.id, ...reply } : null);
    });
  }

  return { requests, notifications };
}

function approvalPayload(): McpElicitationPayload {
  return {
    v: 1,
    title: "Confirm Gmail draft send",
    source: "google-workspace",
    message: "Allow sending the release summary email?",
    requestedSchema: {
      type: "object",
      properties: {
        decision: {
          type: "string",
          title: "Decision",
          enum: ["allow", "deny"],
          enumNames: ["Allow once", "Don't allow"],
        },
      },
      required: ["decision"],
    },
  };
}

test.each(["webMessage", "webKit"] as const)(
  "embedded %s WebView authenticates /browsers/:threadId via native bridge Bearer tokens",
  async (transport) => {
    const nativeToken = `native-jwt-${transport}`;
    const host = installNativeHost({
      transport,
      tokenForRequest: () => {
        return nativeToken;
      },
    });
    const session = arrangeNativePage(context);
    const seenAuthHeaders: (string | null)[] = [];
    context.mocks.api(browserContract.get, ({ request, respond }) => {
      seenAuthHeaders.push(request.headers.get("authorization"));
      return respond(200, {
        browser: session.viewer.browser,
        viewer: session.viewer,
      });
    });

    await session.openPage();

    const address = await screen.findByLabelText("Address");
    await waitFor(() => {
      expect(address).toHaveValue("https://example.com");
    });
    expect(seenAuthHeaders).toContain(`Bearer ${nativeToken}`);
    expect(
      host.requests.some((req) => {
        return req.type === "getSession";
      }),
    ).toBeTruthy();
    expect(
      host.requests.some((req) => {
        return req.type === "getToken";
      }),
    ).toBeTruthy();
  },
);

test("embedded /elicitation MemberConfirmation delegates reverification to native bridge and refreshes token with forceRefresh", async () => {
  let reverifyAttempts = 0;
  let currentToken = "native-jwt-initial";
  const host = installNativeHost({
    transport: "webMessage",
    reverify: () => {
      reverifyAttempts += 1;
      return reverifyAttempts > 1;
    },
    tokenForRequest: (req) => {
      if (req.forceRefresh) {
        currentToken = "native-jwt-reverified";
      }
      return currentToken;
    },
  });

  const requestId = crypto.randomUUID();
  const threadId = RUN_THREAD_ID;
  mockAuthorizationCallbackThread(context, threadId);
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  context.mocks.api(mcpConnectorsContract.toolForm, ({ respond }) => {
    return respond(200, {
      token: crypto.randomUUID(),
      source: "okou",
      payload: approvalPayload(),
    });
  });
  const answerAuthHeaders: (string | null)[] = [];
  context.mocks.api(
    mcpConnectorsContract.answerToolForm,
    ({ request, respond }) => {
      answerAuthHeaders.push(request.headers.get("authorization"));
      return respond(200, { message: "Resume " + requestId, refused: false });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ respond }) => {
    return respond(201, { threadId });
  });

  const url = new URL(
    buildElicitationActionUrl({
      origin: ORIGIN,
      requestId,
      threadId,
      payload: {
        ...approvalPayload(),
        confirmation: "member",
      },
    }),
  );
  await setupPage({
    context,
    host: "app.okou.ai",
    path: url.pathname + url.search,
  });

  const card = await screen.findByTestId("elicitation-action-card");
  const view = within(card);
  click(await view.findByText("Allow once"));
  click(await findEnabledButton("Submit", card));

  await waitFor(() => {
    expect(reverifyAttempts).toBe(1);
  });
  const retryButton = await findEnabledButton("Submit", card);
  expect(answerAuthHeaders).toStrictEqual([]);

  click(retryButton);
  await expect(view.findByRole("status")).resolves.toHaveTextContent(
    "Response submitted",
  );
  expect(reverifyAttempts).toBe(2);
  expect(
    host.requests.some((req) => {
      return req.type === "getToken" && req.forceRefresh === true;
    }),
  ).toBeTruthy();
  expect(answerAuthHeaders).toStrictEqual(["Bearer native-jwt-reverified"]);
});

test("embedded /?settings=model skips onboarding redirect and notifies close on dismiss", async () => {
  const host = installNativeHost({ transport: "webMessage" });
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({ activeIncidents: [] });
  });

  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/?settings=model",
  });

  const dialog = await screen.findByRole("dialog");
  expect(window.location.pathname).toBe("/");
  click(await findEnabledButton("Close", dialog));

  await waitFor(() => {
    expect(host.notifications).toContainEqual({
      type: "close",
      reason: "settings_dismissed",
    });
  });
});

test("embedded workspace rename notifies workspaceUpdated and workspace exit notifies workspace_exited without redirecting", async () => {
  const host = installNativeHost({ transport: "webMessage" });
  const workspace = {
    id: "org_native_embedded",
    name: "Native Workspace",
    role: "admin",
  } as const;
  context.mocks.data.org(workspace);
  context.mocks.api(orgContract.get, ({ respond }) => {
    return respond(200, workspace);
  });
  context.mocks.api(orgContract.update, ({ body, respond }) => {
    return respond(200, { ...workspace, name: body.name ?? workspace.name });
  });
  context.mocks.api(orgDeleteContract.delete, ({ respond }) => {
    return respond(200, { message: "Workspace deleted" });
  });

  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/?settings=general",
  });

  const nameInput = await screen.findByPlaceholderText("Workspace name");
  await fill(nameInput, "Renamed Workspace");
  click(await findEnabledButton("Save changes"));

  await waitFor(() => {
    expect(host.notifications).toContainEqual({ type: "workspaceUpdated" });
  });

  click(await findEnabledButton("Delete"));
  await fill(await screen.findByPlaceholderText("confirm"), "confirm");
  click(await findEnabledButton("Delete workspace"));

  await waitFor(() => {
    expect(
      host.notifications.filter((notification) => {
        return (
          notification.type === "close" &&
          notification.reason === "workspace_exited"
        );
      }),
    ).toHaveLength(1);
  });
  expect(window.location.pathname).toBe("/");
});

test("embedded WebView surfaces AuthV1LoadError when native getSession fails", async () => {
  installNativeHost({
    transport: "webMessage",
    sessionError: "Native session unavailable",
  });
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.json({ activeIncidents: [] });
  });

  const started = await startPage({
    context,
    host: "app.okou.ai",
    path: "/browsers/a0000000-0000-4000-a000-000000000871",
    featureSwitches: { [FeatureSwitchKey.CloudBrowserPanel]: true },
  });

  await expect(screen.findByRole("alert")).resolves.toBeVisible();
  await started.content;
});
