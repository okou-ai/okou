import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import {
  mcpConnectorsContract,
  type ToolRequest,
  type ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
const slug = "google-workspace-drive-mcp";
const slides = "google-workspace-slides-mcp";
const docs = "google-workspace-docs-mcp";
const sheets = "google-workspace-sheets-mcp";
const calendar = "google-workspace-calendar-mcp";
const people = "google-workspace-people-mcp";
const connectors = createConnectorBddApi(context);
const mcp = setupApp({ context, routes: mcpConnectorsRoutes })(
  mcpConnectorsContract,
);

async function driveAccount() {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const connectionId = await connectWorkspace(actor, slug);
  const { id: threadId } = await createChatFilesBddApi(context).createThread(
    actor,
    { model: null },
  );
  return { actor, connectionId, threadId };
}

async function connectWorkspace(
  actor: ApiTestUser,
  connector:
    | typeof slug
    | typeof slides
    | typeof docs
    | typeof sheets
    | typeof calendar
    | typeof people,
) {
  const services = {
    [slug]: ["drive", "drive"],
    [slides]: ["slides", "presentations"],
    [docs]: ["docs", "documents"],
    [sheets]: ["sheets", "spreadsheets"],
    [calendar]: [
      "calendar",
      "calendar.calendarlist.readonly",
      "calendar.events",
    ],
    [people]: [
      "people",
      "contacts.readonly",
      "directory.readonly",
      "userinfo.profile",
    ],
  } as const;
  const [code, ...scopes] = services[connector];
  mockGoogleDriveConnectorOAuth({
    grantedScope: [...scopes, "userinfo.email"]
      .map((scope) => {
        return "https://www.googleapis.com/auth/" + scope;
      })
      .join(" "),
  });
  const started = await connectors.startOauth(actor, connector, "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google OAuth state");
  }
  const callback = await connectors.completeOauthCallbackResult(connector, {
    code,
    state,
  });
  expect(callback.body.status).toBe("success");
  const [account] = await connectors.listBuiltinConnectorAccounts(
    actor,
    connector,
  );
  if (!account) {
    throw new Error("Missing connected account");
  }
  return account.id;
}

test("drive and Slides isolate same-user credentials, permissions and endpoints and stop an active Run on rollback", async () => {
  const { actor, connectionId, threadId } = await driveAccount();
  const slidesId = await connectWorkspace(actor, slides);
  expect(slidesId).not.toBe(connectionId);
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      const routes = async () => {
        const list = await accept(mcp.list({ headers }), [200]);
        return list.body.connectors.filter((entry) => {
          return entry.slug === slug || entry.slug === slides;
        });
      };
      const endpoints = await routes();
      expect(endpoints).toHaveLength(2);
      const firewall = createFirewallApi(context);
      const host = { authorization: "Bearer " + execution.firewallToken };
      const access = (server: "drive" | "slides", endpoint: string) => {
        const name = server === "drive" ? slug : slides;
        const token =
          server === "drive"
            ? "GOOGLE_DRIVE_MCP_TOKEN"
            : "GOOGLE_SLIDES_MCP_TOKEN";
        return {
          authHeaders: { Authorization: "Bearer " + secretTemplate(token) },
          matchedFirewall: {
            name,
            connectorSlug: name,
            sourceId: server === "drive" ? connectionId : slidesId,
            apiId: name + ":0",
            base: endpoint,
            routingVariables: {},
          },
          mcpRequest: { endpoint },
        };
      };
      for (const [server, name, id, toolName] of [
        ["drive", slug, connectionId, "search_files"],
        ["slides", slides, slidesId, "read_presentation"],
      ] as const) {
        const endpoint = "https://" + server + "mcp.googleapis.com/mcp/v1";
        expect(endpoints).toContainEqual(
          expect.objectContaining({
            slug: name,
            connectionId: id,
            server,
            endpoint,
            toolPermissions: expect.objectContaining({ allowed: [toolName] }),
          }),
        );
        expect(execution.networkPolicies?.[name]?.mcpTools).toStrictEqual({
          [endpoint]: [toolName],
        });
        const grant = await firewall.requestFirewallAuth(
          host,
          access(server, endpoint),
          [200],
        );
        expect(grant.body).toMatchObject({
          headers: { Authorization: "Bearer drive-access-" + server },
        });
        const other = server === "drive" ? "slides" : "drive";
        await firewall.requestFirewallAuth(
          host,
          access(other, endpoint),
          [424],
        );
      }
      const write = {
        headers,
        body: {
          action: "call" as const,
          slug,
          connectionId,
          server: "drive",
          toolName: "share_file",
          arguments: {
            fileId: "preview",
            emailAddress: "reader@example.com",
            role: "reader",
          },
        },
      };
      const pending = await accept(mcp.tools(write), [200]);
      expect(pending.body).toMatchObject({ kind: "approval", source: "okou" });
      if (pending.body.kind !== "approval") {
        throw new Error("Missing share approval");
      }
      const member = { authorization: "Bearer clerk-session" };
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const query = { requestId: pending.body.requestId, threadId };
      const form = await accept(
        mcp.toolForm({ headers: member, query }),
        [200],
      );
      if (!("token" in form.body)) {
        throw new Error("Expected pending share grant");
      }
      expect(form.body.payload.message).toContain(
        "Allow Google Drive to use share_file",
      );
      await connectors.updateFeatureSwitches(actor, {
        _googleOAuthRemediation: false,
      });
      await accept(mcp.toolForm({ headers: member, query }), [404]);
      await accept(
        mcp.answerToolForm({
          headers: member,
          body: {
            ...query,
            token: form.body.token,
            grant: { slug, toolName: "share_file" },
            answer: { action: "accept", content: { duration: "1h" } },
          },
        }),
        [404],
      );
      await expect(routes()).resolves.toStrictEqual([]);
      await accept(mcp.tools(write), [404]);
      await firewall.requestFirewallAuth(
        host,
        access("drive", "https://drivemcp.googleapis.com/mcp/v1"),
        [424],
      );
      await firewall.requestFirewallAuth(
        host,
        access("slides", "https://slidesmcp.googleapis.com/mcp/v1"),
        [424],
      );
    },
  );
});

test("isolates editor accounts and blocks both services and pending approvals on rollback", async () => {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const docsId = await connectWorkspace(actor, docs);
  const sheetsId = await connectWorkspace(actor, sheets);
  expect(docsId).not.toBe(sheetsId);
  const { id } = await createChatFilesBddApi(context).createThread(actor, {
    model: null,
  });
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    id,
    async ({ headers, execution }) => {
      const documents = "https://docsmcp.googleapis.com/mcp/v1";
      const spreadsheets = "https://sheetsmcp.googleapis.com/mcp/v1";
      const values = ["get_spreadsheet", "get_values"];
      expect(execution.networkPolicies?.[docs]?.mcpTools).toStrictEqual({
        [documents]: ["read_doc"],
      });
      expect(execution.networkPolicies?.[sheets]?.mcpTools).toStrictEqual({
        [spreadsheets]: values,
      });
      const edit = {
        action: "call" as const,
        slug: docs,
        server: "docs",
        toolName: "update_doc",
        arguments: {
          documentId: "plan",
          requests: [{ insertText: { text: "Next", location: { index: 1 } } }],
        },
      };
      await accept(
        mcp.tools({ headers, body: { ...edit, connectionId: sheetsId } }),
        [404],
      );
      const pending = await accept(
        mcp.tools({ headers, body: { ...edit, connectionId: docsId } }),
        [200],
      );
      if (pending.body.kind !== "approval") {
        throw new Error("Expected a Docs approval");
      }
      const member = { authorization: "Bearer clerk-session" };
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const query = { requestId: pending.body.requestId, threadId: id };
      const form = await accept(
        mcp.toolForm({ headers: member, query }),
        [200],
      );
      if (!("token" in form.body)) {
        throw new Error("Expected a pending Docs edit");
      }
      const editors = await accept(mcp.list({ headers }), [200]);
      expect(editors.body.connectors).toContainEqual(
        expect.objectContaining({
          slug: sheets,
          connectionId: sheetsId,
          endpoint: spreadsheets,
          toolPermissions: expect.objectContaining({ allowed: values }),
        }),
      );
      await connectors.updateFeatureSwitches(actor, {
        _googleOAuthRemediation: false,
      });
      await accept(mcp.toolForm({ headers: member, query }), [404]);
      await accept(
        mcp.answerToolForm({
          headers: member,
          body: {
            ...query,
            token: form.body.token,
            grant: { slug: docs, toolName: edit.toolName },
            answer: { action: "accept", content: { duration: "1h" } },
          },
        }),
        [404],
      );
      const remaining = await accept(mcp.list({ headers }), [200]);
      expect(remaining.body.connectors).toStrictEqual([]);
      await accept(
        mcp.tools({ headers, body: { ...edit, connectionId: docsId } }),
        [404],
      );
      await accept(
        mcp.tools({
          headers,
          body: {
            action: "call",
            slug: sheets,
            connectionId: sheetsId,
            toolName: "get_values",
            arguments: { spreadsheetId: "plan", range: "Data!A1" },
          },
        }),
        [404],
      );
    },
  );
});

test("calendar and Contacts enforce separate tool, credential and live rollback boundaries", async () => {
  const actor = createBddApi(context).user();
  await connectors.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
    _googleCalendarOAuthRemediation: true,
    _googleContactsOAuthRemediation: true,
  });
  const calendarId = await connectWorkspace(actor, calendar);
  const peopleId = await connectWorkspace(actor, people);
  const { id: threadId } = await createChatFilesBddApi(context).createThread(
    actor,
    { model: null },
  );
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      const schedule = "https://calendarmcp.googleapis.com/mcp/v1";
      const directory = "https://people.googleapis.com/mcp/v1";
      const calendarReads = [
        "get_event",
        "list_calendars",
        "list_events",
        "search_events",
        "suggest_time",
      ];
      const contactReads = [
        "get_user_profile",
        "search_contacts",
        "search_directory_people",
      ];
      expect(execution.networkPolicies?.[calendar]?.mcpTools).toStrictEqual({
        [schedule]: calendarReads,
      });
      expect(execution.networkPolicies?.[people]?.mcpTools).toStrictEqual({
        [directory]: contactReads,
      });
      const list = await accept(mcp.list({ headers }), [200]);
      expect(list.body.connectors).toContainEqual(
        expect.objectContaining({
          slug: people,
          connectionId: peopleId,
          endpoint: directory,
          toolPermissions: { allowed: contactReads, presets: contactReads },
        }),
      );
      const firewall = createFirewallApi(context);
      const host = { authorization: "Bearer " + execution.firewallToken };
      const access = (endpoint: string) => {
        return {
          authHeaders: {
            Authorization:
              "Bearer " + secretTemplate("GOOGLE_PEOPLE_MCP_TOKEN"),
          },
          matchedFirewall: {
            name: people,
            connectorSlug: people,
            sourceId: peopleId,
            apiId: people + ":0",
            base: directory,
            routingVariables: {},
          },
          mcpRequest: { endpoint },
        };
      };
      const authorized = await firewall.requestFirewallAuth(
        host,
        access(directory),
        [200],
      );
      expect(authorized.body).toMatchObject({
        headers: { Authorization: "Bearer drive-access-people" },
      });
      await firewall.requestFirewallAuth(
        host,
        access("https://people.googleapis.com/v1/people:searchContacts"),
        [424],
      );
      await firewall.requestFirewallAuth(host, access(schedule), [424]);
      const contact = {
        slug: people,
        connectionId: peopleId,
        server: "people",
        action: "call" as const,
        arguments: { query: "Alice" },
      };
      for (const toolName of [
        "create_contact",
        "list_contacts",
        "list_contact_groups",
      ]) {
        await accept(
          mcp.tools({ headers, body: { ...contact, toolName } }),
          [404],
        );
      }
      const invite = {
        slug: calendar,
        connectionId: calendarId,
        server: "calendar",
        action: "call" as const,
        toolName: "create_event",
        arguments: { summary: "Planning" },
      };
      await accept(
        mcp.tools({
          headers,
          body: { ...invite, toolName: "create_calendar" },
        }),
        [404],
      );
      await accept(
        mcp.tools({ headers, body: { ...invite, connectionId: peopleId } }),
        [404],
      );
      const pending = await accept(mcp.tools({ headers, body: invite }), [200]);
      if (pending.body.kind !== "approval") {
        throw new Error("Expected Calendar grant");
      }
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const query = { requestId: pending.body.requestId, threadId };
      const member = { authorization: "Bearer clerk-session" };
      const form = await accept(
        mcp.toolForm({ headers: member, query }),
        [200],
      );
      if (!("token" in form.body)) {
        throw new Error("Missing Calendar form");
      }
      await connectors.updateFeatureSwitches(actor, {
        _googleCalendarOAuthRemediation: false,
      });
      await accept(
        mcp.answerToolForm({
          headers: member,
          body: {
            ...query,
            token: form.body.token,
            grant: { slug: calendar, toolName: invite.toolName },
            answer: { action: "accept", content: { duration: "1h" } },
          },
        }),
        [404],
      );
      await accept(mcp.tools({ headers, body: invite }), [404]);
      const remaining = await accept(mcp.list({ headers }), [200]);
      expect(remaining.body.connectors).toStrictEqual([
        expect.objectContaining({ slug: people, connectionId: peopleId }),
      ]);
      const lookup = { ...contact, toolName: "search_contacts" };
      const found = await accept(mcp.tools({ headers, body: lookup }), [200]);
      expect(found.body).toMatchObject({
        kind: "ready",
        arguments: lookup.arguments,
      });
      await connectors.updateFeatureSwitches(actor, {
        _googleContactsOAuthRemediation: false,
      });
      await accept(mcp.tools({ headers, body: lookup }), [404]);
      await firewall.requestFirewallAuth(host, access(directory), [424]);
    },
  );
});

test("a Drive upload keeps both approvals bound to the same bytes and consumes the Google answer once", async () => {
  const { actor, connectionId, threadId } = await driveAccount();
  const member = { authorization: "Bearer clerk-session" };
  const grant = { slug, toolName: "create_file" };
  const tool = { ...grant, connectionId };
  const upload = { byteLength: 300_000, sha256: "a".repeat(64) };
  const other = { ...upload, sha256: "b".repeat(64) };
  const args = {
    title: "report.bin",
    contentMimeType: "application/octet-stream",
    base64Content: upload,
  };
  const input = { ...tool, server: "drive", arguments: args };
  const answer = {
    action: "accept" as const,
    content: { approval_choice: "ALLOW_ONCE" },
  };
  await createRunConnectorSelectionHelper(context).withThreadRun(
    actor,
    threadId,
    async ({ headers, execution }) => {
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const authorize = async (
        requestId: string,
        actionUrl: string,
        provider: boolean,
      ) => {
        const query = { requestId, threadId };
        const form = await accept(
          mcp.toolForm({ headers: member, query }),
          [200],
        );
        if (!("token" in form.body)) {
          throw new Error("Missing pending Drive approval");
        }
        const decision = provider
          ? answer
          : { action: "accept" as const, content: { duration: "1h" } };
        await accept(
          actions.decide({
            headers: member,
            params: { actionId: new URL(actionUrl).pathname.slice(9) },
            body: {
              choice: "respond",
              token: form.body.token,
              answer: decision,
            },
          }),
          [200],
        );
        const resume = (reference?: typeof upload) => {
          return mcp.tools({
            headers,
            body: { ...tool, action: "resume", requestId, upload: reference },
          });
        };
        await accept(resume(), [409]);
        await accept(resume(other), [409]);
        const ready = await accept(resume(upload), [200]);
        expect(ready.body).toMatchObject({ kind: "ready", arguments: args });
      };
      const permission = await accept(
        mcp.tools({ headers, body: { ...input, action: "call" } }),
        [200],
      );
      if (
        permission.body.kind !== "approval" ||
        permission.body.source !== "okou"
      ) {
        throw new Error("Missing Okou grant");
      }
      await authorize(
        permission.body.requestId,
        permission.body.actionUrl,
        false,
      );
      const provider = await accept(
        mcp.tools({
          headers,
          body: {
            ...input,
            action: "confirm",
            prompt: {
              key: "decision",
              state: "drive-state",
              payload: {
                v: 1,
                message: "Create report.bin?",
                requestedSchema: {
                  type: "object",
                  required: ["approval_choice"],
                  properties: {
                    approval_choice: {
                      type: "string",
                      enum: ["ALLOW_ONCE", "DENY_ONCE"],
                    },
                  },
                },
              },
            },
          },
        }),
        [200],
      );
      if (
        provider.body.kind !== "approval" ||
        provider.body.source !== "provider"
      ) {
        throw new Error("Missing Drive confirmation");
      }
      const confirmationId = provider.body.requestId;
      await authorize(confirmationId, provider.body.actionUrl, true);
      const endpoint = "https://drivemcp.googleapis.com/mcp/v1";
      const firewall = createFirewallApi(context);
      const check = (ref: typeof upload, status: 200 | 403) => {
        return firewall.requestFirewallAuth(
          { authorization: "Bearer " + execution.firewallToken },
          {
            authHeaders: {
              Authorization:
                "Bearer " + secretTemplate("GOOGLE_DRIVE_MCP_TOKEN"),
            },
            matchedFirewall: {
              name: slug,
              connectorSlug: slug,
              sourceId: connectionId,
              apiId: slug + ":0",
              base: endpoint,
              routingVariables: {},
            },
            mcpRequest: {
              endpoint,
              confirmation: {
                name: grant.toolName,
                arguments: { ...args, base64Content: ref },
                confirmationId,
                requestState: "drive-state",
                inputResponses: { decision: answer },
              },
            },
          },
          [status],
        );
      };
      await check(other, 403);
      await check(upload, 200);
      await check(upload, 403);
    },
  );
});

const editorChanges: readonly {
  server: string;
  editor: typeof slides | typeof docs | typeof sheets | typeof calendar;
  toolName: string;
  args: Extract<ToolRequest, { action: "call" }>["arguments"];
}[] = [
  {
    server: "slides",
    editor: slides,
    toolName: "update_presentation",
    args: {
      presentationId: "existing-deck",
      writeControl: { requiredRevisionId: "revision-1" },
      requests: [{ createSlide: { objectId: "summary", insertionIndex: 1 } }],
    },
  },
  {
    server: "docs",
    editor: docs,
    toolName: "update_doc",
    args: {
      documentId: "existing-doc",
      writeControl: { requiredRevisionId: "revision-2" },
      requests: [
        {
          insertText: {
            location: { index: 1, tabId: "tab-1" },
            text: "Summary",
          },
        },
      ],
    },
  },
  {
    server: "sheets",
    editor: sheets,
    toolName: "update_formulas",
    args: {
      spreadsheetId: "existing-sheet",
      range: "Data!C2",
      formulas: [["=A2+B2"]],
    },
  },
  {
    server: "sheets",
    editor: sheets,
    toolName: "batch_clear_values",
    args: {
      spreadsheetId: "existing-sheet",
      ranges: ["Data!A2:B2", "Data!D4"],
    },
  },
  {
    server: "calendar",
    editor: calendar,
    toolName: "create_event",
    args: {
      calendarId: "primary",
      summary: "Planning",
      startTime: "2027-02-02T09:00:00Z",
      endTime: "2027-02-02T09:30:00Z",
      attendeeEmails: ["guest@example.test"],
    },
  },
  {
    server: "calendar",
    editor: calendar,
    toolName: "update_event",
    args: { calendarId: "primary", eventId: "planning", summary: "Review" },
  },
  {
    server: "calendar",
    editor: calendar,
    toolName: "delete_event",
    args: { calendarId: "primary", eventId: "planning" },
  },
  {
    server: "calendar",
    editor: calendar,
    toolName: "respond_to_event",
    args: {
      calendarId: "primary",
      eventId: "planning",
      responseStatus: "ACCEPTED",
    },
  },
];

test.each(editorChanges)(
  "$toolName resumes the approved changes without Drive and respects a subsequent Google refusal",
  async ({ server, editor, toolName, args }) => {
    const actor = createBddApi(context).user();
    await connectors.updateFeatureSwitches(actor, {
      _googleOAuthRemediation: editor !== calendar,
      _googleCalendarOAuthRemediation: editor === calendar,
    });
    const connectionId = await connectWorkspace(actor, editor);
    const { id: threadId } = await createChatFilesBddApi(context).createThread(
      actor,
      { model: null },
    );
    const grant = { slug: editor, toolName };
    const target = { ...grant, connectionId };
    await createRunConnectorSelectionHelper(context).withThreadRun(
      actor,
      threadId,
      async ({ headers }) => {
        const input = { ...target, server, arguments: args };
        const member = { authorization: "Bearer clerk-session" };
        createRouteMocks(context).clerk.session(
          actor.userId,
          actor.orgId,
          actor.orgRole,
        );
        const decide = async (
          pending: ToolResult,
          source: "okou" | "provider",
        ) => {
          if (pending.kind !== "approval" || pending.source !== source) {
            throw new Error("Missing " + source + " editor approval");
          }
          const { requestId } = pending;
          const form = await accept(
            mcp.toolForm({ headers: member, query: { requestId, threadId } }),
            [200],
          );
          if (!("token" in form.body)) {
            throw new Error("Missing editor form");
          }
          if (source === "okou") {
            expect(form.body.payload.message).toContain(
              "Allow Google " +
                server[0]!.toUpperCase() +
                server.slice(1) +
                " to use " +
                toolName,
            );
          } else {
            expect(form.body.payload.source).toBe(editor);
          }
          await accept(
            actions.decide({
              headers: member,
              params: {
                actionId: new URL(pending.actionUrl).pathname.slice(9),
              },
              body: {
                choice: "respond",
                token: form.body.token,
                answer: {
                  action: "accept",
                  content:
                    source === "okou"
                      ? { duration: "1h" }
                      : { approval_choice: "DENY_ONCE" },
                },
              },
            }),
            [200],
          );
          const resume = () => {
            return mcp.tools({
              headers,
              body: { ...target, action: "resume", requestId },
            });
          };
          const result = await accept(resume(), [200]);
          await accept(resume(), [409]);
          return result.body;
        };
        const grantRequest = await accept(
          mcp.tools({ headers, body: { ...input, action: "call" } }),
          [200],
        );
        await expect(decide(grantRequest.body, "okou")).resolves.toMatchObject({
          kind: "ready",
          arguments: args,
        });
        const confirmation = await accept(
          mcp.tools({
            headers,
            body: {
              ...input,
              action: "confirm",
              prompt: {
                key: "decision",
                state: "editor-state",
                payload: {
                  v: 1,
                  message: "Apply these changes?",
                  requestedSchema: {
                    type: "object",
                    required: ["approval_choice"],
                    properties: {
                      approval_choice: {
                        type: "string",
                        enum: ["ALLOW_ONCE", "DENY_ONCE"],
                      },
                    },
                  },
                },
              },
            },
          }),
          [200],
        );
        await expect(
          decide(confirmation.body, "provider"),
        ).resolves.toStrictEqual({
          kind: "refused",
        });
      },
    );
  },
);
