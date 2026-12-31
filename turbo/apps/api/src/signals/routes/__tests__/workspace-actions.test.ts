import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionInputId } from "@okouai/api-contracts/validators/chat-action-input";
import type { WorkspaceOperation } from "@okouai/api-contracts/validators/workspace-operation";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { chatActionsRoutes } from "../chat-actions";
import { mockGoogleDriveConnectorOAuth } from "./helpers/api-bdd-connectors";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";

import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";

const context = testContext();
const access = createChatConnectorAccessApi(context);
const fixture = createChatEventsFixture(context);
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
const services = {
  contacts: [
    "people",
    "contacts.readonly",
    "directory.readonly",
    "userinfo.profile",
  ],
  drive: ["drive", "drive"],
  calendar: ["calendar", "calendar.calendarlist.readonly", "calendar.events"],
  sheets: ["sheets", "spreadsheets"],
} as const;

async function propose(
  service: keyof typeof services,
  operation: WorkspaceOperation,
) {
  const { actor } = await fixture.entitledNativeChatActor();
  const [target, ...scopes] = services[service];
  const slug = "google-" + service;
  const mcp = "google-workspace-" + target + "-mcp";
  const { connectors } = fixture;
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
    _googleCalendarOAuthRemediation: true,
    _googleContactsOAuthRemediation: true,
  });
  async function connect(
    connector: string,
    code: string,
    permissions: string[],
    subject = "test-owner",
  ) {
    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: subject,
        email: "reviewer@example.test",
        name: "Test Owner",
      },
      grantedScope: [...permissions, "userinfo.email"]
        .map((name) => {
          return "https://www.googleapis.com/auth/" + name;
        })
        .join(" "),
    });
    const start = await connectors.startOauth(actor, connector, "oauth");
    const state = new URL(start.authorizationUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Expected an OAuth grant");
    }
    const response = await connectors.completeOauthCallbackResult(connector, {
      state,
      code,
    });
    expect(response.body.status).toBe("success");
    const [account] = await connectors.listBuiltinConnectorAccounts(
      actor,
      connector,
    );
    if (!account) {
      throw new Error("Expected an account");
    }
    return account.id;
  }
  const connectionId = await connect(mcp, "mcp", scopes);
  const { runId, threadId } = await fixture.sendChatRun(actor, {
    prompt: "Review a Google Workspace task",
    model: "claude-fable-5-1",
  });
  const original = await fixture.runExecution(runId);
  function issue() {
    return actions.create({
      headers: {
        authorization: "Bearer " + okouTokenFromExecution(original.execution),
      },
      body: {
        schemaVersion: 1,
        request: {
          actionType: "google.workspace",
          arguments: { connectionId, operation },
        },
      },
    });
  }
  const { actionId, url } = (await accept(issue(), [201])).body;
  const params = { actionId };
  const headers = fixture.sessionHeaders(actor);
  const read = () => {
    return actions.get({ headers, params, query: { details: "grouped" } });
  };
  const approve = (authorizedConnectionId: string) => {
    return actions.decide({
      headers,
      params,
      body: { choice: "workspace", authorizedConnectionId },
    });
  };
  const authorize = (subject?: string) => {
    return connect(
      slug,
      "member",
      [service === "sheets" ? "spreadsheets" : service],
      subject,
    );
  };
  async function publish() {
    await fixture.webhooks.requestAgentEvents(
      {
        runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: { content: [{ type: "text", text: url }] },
          },
        ],
      },
      original.sandboxHeaders,
      [200],
    );
    await fixture.completeChatRunOk(runId, original.sandboxHeaders, {
      lastEventSequence: 0,
    });
  }
  fixture.mockPiObjectStore();
  return {
    params,
    headers,
    actor,
    connect,
    issue,
    actionId,
    read,
    authorize,
    approve,
    publish,
    connectionId,
    original,
    threadId,
  };
}

test("a published contact card uses only the matching OAuth account and continues once with a private result", async () => {
  const card = await propose("contacts", {
    kind: "contacts.create",
    fields: { names: [{ givenName: "Example" }] },
  });
  expect((await accept(card.issue(), [201])).body.actionId).toBe(card.actionId);
  const preview = await accept(card.read(), [200]);
  expect(preview.body.request).toStrictEqual({
    actionType: "mcp.elicitation",
    arguments: {
      elicitationId: card.actionId,
      payload: { v: 1, confirmation: "member" },
    },
  });
  expect(preview.body.dialog).toMatchObject({
    reviewRequired: true,
    connectorTarget: { kind: "builtin", connectorSlug: "google-contacts" },
    actions: [{ id: "deny" }],
  });
  const readAccess = () => {
    return actions.workspaceAccess({
      params: card.params,
      headers: card.headers,
    });
  };
  expect((await accept(readAccess(), [200])).body).toMatchObject({
    connectorSlug: "google-contacts",
    intent: "add",
  });
  expect(preview.body.dialog.details.join(" ")).toContain("Example");
  const authorized = await card.authorize();
  expect((await accept(readAccess(), [200])).body).toMatchObject({
    intent: "ready",
    connectionId: authorized,
  });
  await accept(card.approve(authorized), [409]);
  await card.publish();
  // A separate connector may change while the member is reading the card.
  await card.connect("google-drive", "unrelated", ["drive"]);
  expect((await accept(readAccess(), [200])).body.connectionId).toBe(
    authorized,
  );
  await accept(card.approve(card.connectionId), [409]);
  await accept(
    actions.decide({
      params: card.params,
      headers: card.headers,
      body: { choice: "approve" },
    }),
    [409],
  );
  await accept(
    actions.decide({
      params: card.params,
      headers: {
        authorization:
          "Bearer " + okouTokenFromExecution(card.original.execution),
      },
      body: { choice: "workspace", authorizedConnectionId: authorized },
    }),
    [401, 403],
  );
  const writes: string[] = [];
  server.use(
    http.post(
      "https://people.googleapis.com/v1/people:createContact",
      async ({ request }) => {
        writes.push(await request.text());
        if (
          request.headers.get("authorization") !== "Bearer drive-access-member"
        ) {
          return new HttpResponse(null, { status: 403 });
        }
        return HttpResponse.json({ resourceName: "people/123" });
      },
    ),
  );
  const result = await accept(card.approve(authorized), [200]);
  expect(result.body).toMatchObject({ continued: true, status: "approved" });
  await accept(card.approve(authorized), [200]);
  expect(writes).toStrictEqual([
    JSON.stringify({ names: [{ givenName: "Example" }] }),
  ]);
  await accept(readAccess(), [404]);
  const inputId = chatActionInputId(card.actionId);
  const events = await fixture.waitForThreadMessages(
    card.actor,
    card.threadId,
    (items) => {
      return items.some((item) => {
        return item.revokesEventId === inputId;
      });
    },
  );
  const claim = events.events.find((item) => {
    return item.revokesEventId === inputId;
  });
  if (!claim?.runId) {
    throw new Error("Expected a resumed Run");
  }
  const resumed = await fixture.runExecution(claim.runId);
  expect(resumed.execution.prompt).toContain(
    "[Web file] google-contacts.create.json",
  );
  expect(resumed.execution.prompt).not.toContain("people/123");
  await fixture.completeChatRunOk(claim.runId, resumed.sandboxHeaders);
});

test("an uncertain Drive write cannot be replayed or resumed", async () => {
  const card = await propose("drive", {
    kind: "drive.restore",
    fileId: "owned-file",
  });
  const authorized = await card.authorize();
  await card.publish();
  const requests: string[] = [];
  const received = createDeferredPromise<void>(context.signal);
  const reply = createDeferredPromise<void>(context.signal);
  server.use(
    http.patch(
      "https://www.googleapis.com/drive/v3/files/owned-file",
      async ({ request }) => {
        requests.push(await request.text());
        received.resolve();
        await reply.promise;
        return new HttpResponse(null, { status: 503 });
      },
    ),
  );
  const dispatch = accept(card.approve(authorized), [200]);
  await received.promise;
  const unconfirmed = await accept(card.read(), [200]);
  reply.resolve();
  await dispatch;
  expect(unconfirmed.body).toMatchObject({
    status: "approved",
    continued: false,
    dialog: {
      title: "Result unconfirmed. Check Google. Do not repeat this request.",
      actions: [],
    },
  });
  const again = await accept(card.approve(authorized), [200]);
  expect(again.body).toMatchObject({ status: "cancelled", continued: false });
  expect(requests).toStrictEqual(['{"trashed":false}']);
  expect(again.body.dialog.title).toContain("Outcome unclear");
});

test("a different Google subject cannot approve even with a matching address", async () => {
  const card = await propose("calendar", {
    kind: "calendar.freeBusy",
    calendarIds: ["primary"],
    timeMin: "2030-01-01T01:00:00Z",
    timeMax: "2030-01-01T02:00:00Z",
  });
  await card.publish();
  const mismatch = await card.authorize("another-subject");
  await accept(card.approve(mismatch), [409]);
  expect((await accept(card.read(), [200])).body.status).toBe("pending");
  await fixture.connectors.updateFeatureSwitches(card.actor, {
    _googleCalendarOAuthRemediation: false,
  });
  await accept(card.read(), [404]);
});

test("denial and expiry prevent a filtered Sheets update", async () => {
  const card = await propose("sheets", {
    kind: "sheets.values.batchClearByDataFilter",
    spreadsheetId: "sheet1",
    dataFilters: [{ gridRange: { sheetId: 42 } }],
  });
  const authorized = await card.authorize();
  await card.publish();
  const denied = await accept(
    actions.decide({
      params: card.params,
      headers: card.headers,
      body: { choice: "deny" },
    }),
    [200],
  );
  expect(denied.body.status).toBe("denied");
  expect((await accept(card.approve(authorized), [200])).body).toMatchObject({
    status: "denied",
    continued: false,
  });
  const second = await propose("sheets", {
    kind: "sheets.metadata.get",
    spreadsheetId: "sheet2",
    metadataId: 4,
  });
  const other = await second.authorize();
  await second.publish();
  mockNow(now() + 61 * 60 * 1000);
  expect((await accept(second.read(), [200])).body.status).toBe("expired");
  await accept(second.approve(other), [409]);
});

test("concurrent Sheets approvals send the reviewed filtered RAW write exactly once", async () => {
  const data = [
    {
      dataFilter: { developerMetadataLookup: { metadataKey: "test" } },
      values: [["=literal", 3, true]],
    },
  ];
  const card = await propose("sheets", {
    kind: "sheets.values.batchUpdateByDataFilter",
    spreadsheetId: "sheet1",
    data,
  });
  const authorized = await card.authorize();
  await card.publish();
  const writes: unknown[] = [];
  server.use(
    http.post(
      "https://sheets.googleapis.com/v4/spreadsheets/sheet1/values:batchUpdateByDataFilter",
      async ({ request }) => {
        writes.push(await request.json());
        return HttpResponse.json({ totalUpdatedCells: 3 });
      },
    ),
  );
  await Promise.all([
    accept(card.approve(authorized), [200]),
    accept(card.approve(authorized), [200]),
  ]);
  expect((await accept(card.read(), [200])).body).toMatchObject({
    continued: true,
    status: "approved",
  });
  expect(writes).toStrictEqual([{ valueInputOption: "RAW", data }]);
});

test("calendar free/busy submits only the reviewed calendars and date range", async () => {
  const timeMin = "2030-01-01T01:00:00Z";
  const timeMax = "2030-01-01T02:00:00Z";
  const card = await propose("calendar", {
    kind: "calendar.freeBusy",
    calendarIds: ["primary"],
    timeMin,
    timeMax,
  });
  const authorized = await card.authorize();
  await card.publish();
  const queries: unknown[] = [];
  server.use(
    http.post(
      "https://www.googleapis.com/calendar/v3/freeBusy",
      async ({ request }) => {
        queries.push(await request.json());
        return HttpResponse.json({ calendars: { primary: { busy: [] } } });
      },
    ),
  );
  expect(
    (await accept(card.approve(authorized), [200])).body.continued,
  ).toBeTruthy();
  expect(queries).toStrictEqual([
    { timeMin, timeMax, items: [{ id: "primary" }] },
  ]);
});

test("drive transfer stops before writing if the permission names a different recipient", async () => {
  const card = await propose("drive", {
    kind: "drive.transfer",
    fileId: "file1",
    permissionId: "p1",
    recipient: "requested@example.test",
  });
  const authorized = await card.authorize();
  await card.publish();
  const url = "https://www.googleapis.com/drive/v3/files/file1/permissions/p1";
  const methods: string[] = [];
  server.use(
    http.get(url, () => {
      methods.push("GET");
      return HttpResponse.json({
        id: "p1",
        role: "writer",
        type: "user",
        emailAddress: "another@example.test",
      });
    }),
    http.patch(url, () => {
      methods.push("PATCH");
      return HttpResponse.json({});
    }),
  );
  expect((await accept(card.approve(authorized), [200])).body).toMatchObject({
    status: "cancelled",
    continued: false,
  });
  expect(methods).toStrictEqual(["GET"]);
  expect((await accept(card.read(), [200])).body.dialog.title).toContain(
    "No change made",
  );
});

test("a newly denied OAuth account invalidates a published card", async () => {
  const card = await propose("contacts", { kind: "groups.list" });
  const connectionId = await card.authorize();
  await card.publish();
  expect((await accept(card.read(), [200])).body.status).toBe("pending");
  await access.setPolicy(
    card.actor,
    {
      target: { kind: "builtin", connectorSlug: "google-contacts" },
      connectionId,
    },
    false,
  );
  await accept(card.approve(connectionId), [404]);
});

test("calendar ACL requests use the reviewed page size and never return Google error details", async () => {
  const card = await propose("calendar", {
    kind: "acl.list",
    calendarId: "primary",
    pageSize: 5,
    pageToken: "more",
  });
  const authorized = await card.authorize();
  await card.publish();
  const calls: string[] = [];
  server.use(
    http.get(
      "https://www.googleapis.com/calendar/v3/calendars/primary/acl",
      ({ request }) => {
        calls.push(new URL(request.url).search);
        return HttpResponse.json({ error: "provider detail" }, { status: 403 });
      },
    ),
  );
  await accept(card.approve(authorized), [200]);
  const receipt = await accept(card.approve(authorized), [200]);
  expect(receipt.body).toMatchObject({
    status: "cancelled",
    continued: false,
    dialog: { title: "Google declined this request." },
  });
  expect(JSON.stringify(receipt.body)).not.toContain("provider detail");
  expect(calls).toStrictEqual(["?maxResults=5&pageToken=more"]);
});

test("only a matching account and a fixed Workspace operation can be proposed", async () => {
  const card = await propose("drive", { kind: "drive.restore", fileId: "f1" });
  const submit = setupRawAppRequest({ context, routes: chatActionsRoutes });
  const headers = {
    authorization: "Bearer " + okouTokenFromExecution(card.original.execution),
    "content-type": "application/json",
  };
  const attempt = async (operation: unknown, resumePrompt?: string) => {
    const response = await submit(chatActionsContract.create.path, {
      method: "POST",
      headers,
      body: JSON.stringify({
        schemaVersion: 1,
        request: {
          actionType: "google.workspace",
          arguments: { connectionId: card.connectionId, operation },
        },
        resumePrompt,
      }),
    });
    return response.status;
  };
  const valid = { kind: "drive.restore", fileId: "f1" };
  await expect(
    attempt({ ...valid, url: "https://example.test" }),
  ).resolves.toBe(400);
  await expect(attempt({ ...valid, fileId: "../unexpected" })).resolves.toBe(
    400,
  );
  await expect(attempt({ kind: "drive.delete", fileId: "f1" })).resolves.toBe(
    400,
  );
  await expect(
    attempt({ kind: "calendar.delete", calendarId: "primary" }),
  ).resolves.toBe(400);
  await expect(attempt({ kind: "contacts.list" })).resolves.toBe(409);
  await expect(attempt(valid, "Unreviewed follow-up")).resolves.toBe(409);
  await card.publish();
});

test("an explicit MCP denial prevents a corresponding Drive card from executing", async () => {
  const card = await propose("drive", {
    kind: "drive.revoke",
    fileId: "file1",
    permissionId: "p1",
  });
  const authorized = await card.authorize();
  await card.publish();
  await access.applyPermissions(card.actor, {
    target: { kind: "builtin", connectorSlug: "google-workspace-drive-mcp" },
    mode: "patch",
    grants: [{ permission: "share_file", action: "deny" }],
  });
  expect((await card.approve(authorized)).status).toBe(404);
});

test("successful Drive revocation with an empty response continues without a file", async () => {
  const card = await propose("drive", {
    kind: "drive.revoke",
    fileId: "file1",
    permissionId: "p1",
  });
  const authorized = await card.authorize();
  await card.publish();
  const requests: string[] = [];
  server.use(
    http.delete(
      "https://www.googleapis.com/drive/v3/files/file1/permissions/p1",
      ({ request }) => {
        requests.push(request.method);
        return new HttpResponse(null, { status: 204 });
      },
    ),
  );
  const result = await accept(card.approve(authorized), [200]);
  expect(result.body).toMatchObject({ status: "approved", continued: true });
  expect(requests).toStrictEqual(["DELETE"]);
});
