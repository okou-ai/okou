import type { ChatEvent } from "@okouai/api-contracts/contracts/chat-threads";
import {
  workflowsCollectionContract,
  workflowAutomationsContract,
  workflowVisibilityContract,
  type WorkflowAutomationSummary,
} from "@okouai/api-contracts/contracts/workflows";
import { createStore } from "ccstate";
import { HttpResponse, http } from "msw";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createConnectorBddApi } from "./api-bdd-connectors";
import { createRunsApi, type RunModel } from "./api-bdd-runs";
import { createRouteMocks } from "./route-test";
import { readProjectedChatEvents } from "./chat-event-test-reader";
import { workflowAutomationsRoutes } from "../../workflow-automations";
import { updateMaxAutonomyBudgetForTest$ } from "../../../autonomy-budget-limit";
import { workflowsRoutes } from "../../workflows";

const GOOGLE_OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token";
const GOOGLE_USERINFO_URL = "https://www.googleapis.com/oauth2/v2/userinfo";
const NOTION_OAUTH_TOKEN_URL = "https://api.notion.com/v1/oauth/token";

interface GoogleCalendarConnectorOAuthOptions {
  readonly accessToken?: string;
  readonly email?: string;
  readonly subject?: string;
}

/**
 * Google Calendar connector OAuth provider boundary: env client credentials,
 * the shared Google token endpoint (authorization-code exchanges succeed),
 * and the Google userinfo endpoint the connector uses for identity.
 */
export function mockGoogleCalendarConnectorOAuth(
  options: GoogleCalendarConnectorOAuthOptions = {},
): void {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", "google-client-id");
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "google-client-secret");

  server.use(
    http.post(GOOGLE_OAUTH_TOKEN_URL, async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      if (body.get("grant_type") !== "authorization_code") {
        return HttpResponse.json(
          {
            error: "invalid_grant",
            error_description: "Refresh is not granted by this fixture",
          },
          { status: 400 },
        );
      }
      return HttpResponse.json({
        access_token: options.accessToken ?? "calendar-access-token",
        refresh_token: "calendar-refresh-token",
        expires_in: 3600,
        token_type: "Bearer",
        scope:
          "https://www.googleapis.com/auth/calendar https://www.googleapis.com/auth/userinfo.email",
      });
    }),
    http.get(GOOGLE_USERINFO_URL, () => {
      return HttpResponse.json({
        id: options.subject ?? "bdd-calendar-user-id",
        email: options.email ?? "calendar-user@example.com",
        name: "BDD Calendar User",
      });
    }),
  );
}

interface NotionConnectorOAuthOptions {
  readonly botId?: string;
  readonly accessToken?: string;
  readonly ownerId?: string;
  readonly ownerName?: string;
}

/**
 * Notion connector OAuth provider boundary: env client credentials and the
 * Notion token endpoint, which embeds the workspace user identity in the
 * token response (no separate userinfo call).
 */
export function mockNotionConnectorOAuth(
  options: NotionConnectorOAuthOptions = {},
): void {
  mockOptionalEnv("NOTION_OAUTH_CLIENT_ID", "notion-client-id");
  mockOptionalEnv("NOTION_OAUTH_CLIENT_SECRET", "notion-client-secret");

  server.use(
    http.post(NOTION_OAUTH_TOKEN_URL, () => {
      return HttpResponse.json({
        access_token: options.accessToken ?? "notion-access-token",
        bot_id: options.botId,
        refresh_token: "notion-refresh-token",
        expires_in: 3600,
        owner: {
          user: {
            id: options.ownerId ?? "notion-user-1",
            name: options.ownerName ?? "Notion User",
          },
        },
      });
    }),
  );
}

export function createWorkflowsBddApi(context: TestContext) {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const connectors = createConnectorBddApi(context);
  const mocks = createRouteMocks(context);

  function authHeaders() {
    return { authorization: "Bearer clerk-session" } as const;
  }

  function authenticate(actor: ApiTestUser) {
    mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
    return authHeaders();
  }

  const api = {
    user: bdd.user,

    /**
     * Production Given for a workflow-owning org: billing entitlement through
     * the Stripe invoice webhook (which also completes onboarding), a connected
     * personal Claude subscription, and the owner's selected model. The
     * optional timezone flows through the public user-preferences route.
     * `maxAutonomyBudget` lowers the delegation limit for this case through
     * the approved test control, so the real chain exhausts in a few hops;
     * test context restores the production default afterwards.
     */
    async setupWorkflowOrg(
      options: {
        readonly orgId?: string;
        readonly timezone?: string;
        readonly tier?: "pro" | "team";
        readonly model?: RunModel;
        readonly maxAutonomyBudget?: number;
      } = {},
    ): Promise<{
      readonly actor: ApiTestUser;
      readonly customerId: string;
      readonly subscriptionId: string;
      readonly invoiceId: string;
    }> {
      if (options.maxAutonomyBudget !== undefined) {
        createStore().set(
          updateMaxAutonomyBudgetForTest$,
          options.maxAutonomyBudget,
        );
      }
      const actor = bdd.user({ orgId: options.orgId });
      const entitlement = await runs.grantProEntitlement(actor, {
        tier: options.tier,
      });
      if (options.timezone) {
        await bdd.updateUserTimezone(actor, options.timezone);
      }
      await runs.ensurePersonalSubscriptionModel(actor, {
        model: options.model,
      });
      bdd.acceptStorageWrites();
      return { actor, ...entitlement };
    },

    async createWorkflow(
      actor: ApiTestUser,
      options: {
        readonly name: string;
        readonly displayName?: string;
        readonly chatThreadId?: string;
        readonly visibility?: "public" | "private";
        readonly description?: string;
        readonly instruction?: string;
      },
    ): Promise<string> {
      const client = setupApp({ context, routes: workflowsRoutes })(
        workflowsCollectionContract,
      );
      const response = await accept(
        client.create({
          headers: authenticate(actor),
          body: {
            name: options.name,
            ...(options.displayName === undefined
              ? {}
              : { displayName: options.displayName }),
            ...(options.chatThreadId
              ? { chatThreadId: options.chatThreadId }
              : {}),
            visibility: options.visibility ?? "public",
            ...(options.description
              ? { description: options.description }
              : {}),
            ...(options.instruction
              ? { instruction: options.instruction }
              : {}),
          },
        }),
        [201],
      );
      return response.body.id;
    },

    async demoteWorkflow(
      actor: ApiTestUser,
      workflowId: string,
    ): Promise<void> {
      const client = setupApp({ context, routes: workflowsRoutes })(
        workflowVisibilityContract,
      );
      await accept(
        client.demote({
          headers: authenticate(actor),
          params: { workflowId },
        }),
        [200],
      );
    },

    async readAutomation(
      automationId: string,
    ): Promise<WorkflowAutomationSummary> {
      const client = setupApp({
        context,
        routes: workflowAutomationsRoutes,
      })(workflowAutomationsContract);
      const response = await accept(
        client.get({ headers: authHeaders(), params: { id: automationId } }),
        [200],
      );
      return response.body;
    },

    async readThreadEvents(threadId: string): Promise<readonly ChatEvent[]> {
      return await readProjectedChatEvents(context, {
        threadId,
        headers: authHeaders(),
      });
    },

    /**
     * Connects a connector through the public OAuth start + callback routes.
     * The matching provider boundary (mockGmailConnectorOAuth,
     * mockGoogleCalendarConnectorOAuth, mockNotionConnectorOAuth) must be
     * installed first.
     */
    async connectConnector(
      actor: ApiTestUser,
      connectorSlug:
        | "gmail"
        | "google-gmail-mcp"
        | "google-calendar"
        | "google-forms"
        | "notion",
    ): Promise<void> {
      const start = await connectors.startOauth(actor, connectorSlug, "oauth");
      const state = new URL(start.authorizationUrl).searchParams.get("state");
      if (!state) {
        throw new Error(
          `Expected ${connectorSlug} OAuth start URL to include state`,
        );
      }
      await connectors.completeOauthCallbackResult(connectorSlug, {
        code: `${connectorSlug}-code`,
        state,
      });
    },
  };

  return api;
}
