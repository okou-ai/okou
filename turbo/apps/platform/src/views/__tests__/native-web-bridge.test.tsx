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
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../__tests__/page-helper.ts";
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

function nativeSession(): NativeWebSessionData {
  return {
    sessionId: "sess_native_embedded",
    user: {
      id: "user_native_embedded",
      fullName: "Native Member",
      firstName: "Native",
      email: "native@okou.ai",
      imageUrl: "https://images.example.test/native.png",
    },
    organization: {
      id: "org_native_embedded",
      name: "Native Workspace",
      imageUrl: "https://images.example.test/org.png",
      hasImage: true,
    },
  };
}

interface NativeBridgeRequest {
  readonly id?: string;
  readonly type: string;
  readonly forceRefresh?: boolean;
  readonly organizationId?: string;
  readonly reason?: string;
}

interface NativeHostOptions {
  readonly transport: "android" | "apple";
  readonly session?: NativeWebSessionData;
  readonly sessionError?: string;
  readonly tokenForRequest?: (request: NativeBridgeRequest) => string | null;
  readonly reverify?: () => boolean;
}

interface InstalledNativeHost {
  readonly requests: NativeBridgeRequest[];
  readonly notifications: NativeBridgeRequest[];
}

function installNativeHost(options: NativeHostOptions): InstalledNativeHost {
  const requests: NativeBridgeRequest[] = [];
  const notifications: NativeBridgeRequest[] = [];

  const handleRequest = (
    message: NativeBridgeRequest,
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
      if (options.sessionError) {
        return { ok: false, error: options.sessionError };
      }
      return { ok: true, data: options.session ?? nativeSession() };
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

  if (options.transport === "android") {
    const listeners = new Set<(event: MessageEvent<unknown>) => void>();
    const host: OkouAndroidNativeWebHost = {
      postMessage(raw: string) {
        const message = JSON.parse(raw) as NativeBridgeRequest;
        const reply = handleRequest(message);
        if (!reply || !message.id) {
          return;
        }
        queueMicrotask(() => {
          const event = new MessageEvent("message", {
            data: JSON.stringify({ id: message.id, ...reply }),
          });
          for (const listener of Array.from(listeners)) {
            listener(event);
          }
        });
      },
      addEventListener(type, listener) {
        if (type === "message") {
          listeners.add(listener);
        }
      },
      removeEventListener(type, listener) {
        if (type === "message") {
          listeners.delete(listener);
        }
      },
    };
    Object.defineProperty(window, "okouNativeWeb", {
      configurable: true,
      value: host,
    });
    context.signal.addEventListener(
      "abort",
      () => {
        Reflect.deleteProperty(window, "okouNativeWeb");
      },
      { once: true },
    );
  } else {
    const host: OkouAppleNativeWebHost = {
      postMessage(raw: unknown) {
        const message = raw as NativeBridgeRequest;
        const reply = handleRequest(message);
        if (!reply) {
          return Promise.resolve(null);
        }
        return Promise.resolve({ id: message.id, ...reply });
      },
    };
    Object.defineProperty(window, "webkit", {
      configurable: true,
      value: { messageHandlers: { okouNativeWeb: host } },
    });
    context.signal.addEventListener(
      "abort",
      () => {
        Reflect.deleteProperty(window, "webkit");
      },
      { once: true },
    );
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

test.each(["android", "apple"] as const)(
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
    transport: "android",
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
  // First attempt returned verified: false, so nothing was submitted and retry stays available.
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
  const host = installNativeHost({ transport: "android" });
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

  const closeButton = queryAllByRoleFast("button", dialog).find((button) => {
    return (
      button.getAttribute("aria-label") === "Close" ||
      button.textContent?.trim() === "Close"
    );
  });
  if (!closeButton) {
    throw new Error("Expected Close button inside settings dialog");
  }
  click(closeButton);

  await waitFor(() => {
    expect(host.notifications).toContainEqual({
      type: "close",
      reason: "settings_dismissed",
    });
  });
});

test("embedded workspace rename notifies workspaceUpdated and workspace exit notifies workspace_exited without redirecting", async () => {
  const host = installNativeHost({ transport: "android" });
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
  const saveButton = queryAllByRoleFast("button").find((button) => {
    return button.textContent?.trim() === "Save changes";
  });
  if (!saveButton) {
    throw new Error("Expected Save changes button");
  }
  click(saveButton);

  await waitFor(() => {
    expect(host.notifications).toContainEqual({ type: "workspaceUpdated" });
  });

  const deleteTrigger = queryAllByRoleFast("button").find((button) => {
    return button.textContent?.trim() === "Delete";
  });
  if (!deleteTrigger) {
    throw new Error("Expected Delete trigger button");
  }
  click(deleteTrigger);

  const confirmInput = await screen.findByPlaceholderText("confirm");
  await fill(confirmInput, "confirm");

  const confirmDeleteButton = await waitFor(() => {
    const match = queryAllByRoleFast("button").find((button) => {
      return button.textContent?.trim() === "Delete workspace";
    });
    if (!match) {
      throw new Error("Waiting for Delete workspace confirmation button");
    }
    return match;
  });
  click(confirmDeleteButton);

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
    transport: "android",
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
