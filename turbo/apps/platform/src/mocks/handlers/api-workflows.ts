import {
  workflowsCollectionContract,
  workflowsDetailContract,
  workflowAutomationsContract,
  workflowVisibilityContract,
} from "@okouai/api-contracts/contracts/workflows";

import { mockApi } from "../msw-contract.ts";

let mockRecentWorkflowIds: string[] | null = null;

function notFound(workflowId: string) {
  return {
    error: { message: `Workflow not found: ${workflowId}`, code: "NOT_FOUND" },
  };
}

function notFoundAutomation() {
  return {
    error: {
      message: "Workflow automation not found",
      code: "NOT_FOUND",
    },
  };
}

export function resetMockWorkflows(): void {
  mockRecentWorkflowIds = null;
}

export const apiWorkflowsHandlers = [
  mockApi(workflowsCollectionContract.recent, ({ respond }) => {
    return respond(200, { workflowIds: mockRecentWorkflowIds });
  }),

  mockApi(workflowsCollectionContract.importRecent, ({ body, respond }) => {
    mockRecentWorkflowIds ??= [...new Set(body.workflowIds)];
    return respond(200, { workflowIds: mockRecentWorkflowIds });
  }),

  mockApi(workflowsCollectionContract.recordRecentUse, ({ body, respond }) => {
    mockRecentWorkflowIds = [
      ...new Set([...body.workflowIds, ...(mockRecentWorkflowIds ?? [])]),
    ];
    return respond(200, { workflowIds: mockRecentWorkflowIds });
  }),

  mockApi(workflowsCollectionContract.list, ({ respond }) => {
    return respond(200, []);
  }),

  mockApi(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, []);
  }),

  mockApi(workflowsDetailContract.ownerProfile, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowsDetailContract.get, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowsDetailContract.update, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowsDetailContract.delete, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowsDetailContract.copy, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowsDetailContract.chatThread, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowVisibilityContract.getAccess, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowVisibilityContract.updateAccess, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowAutomationsContract.listWorkspace, ({ respond }) => {
    // The ts-rest mock responder retains the legacy spread source's
    // response type even though the canonical contract overrides status 200.
    return respond(200, [] as never);
  }),

  mockApi(workflowAutomationsContract.list, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowAutomationsContract.listForChatThread, ({ respond }) => {
    return respond(200, []);
  }),

  mockApi(workflowAutomationsContract.create, ({ params, respond }) => {
    return respond(404, notFound(params.workflowId));
  }),

  mockApi(workflowAutomationsContract.enable, ({ respond }) => {
    return respond(404, notFoundAutomation());
  }),

  mockApi(workflowAutomationsContract.disable, ({ respond }) => {
    return respond(404, notFoundAutomation());
  }),

  mockApi(workflowAutomationsContract.revealWebhookSecret, ({ respond }) => {
    return respond(404, notFoundAutomation());
  }),

  mockApi(workflowAutomationsContract.run, ({ respond }) => {
    return respond(404, notFoundAutomation());
  }),

  mockApi(workflowAutomationsContract.update, ({ respond }) => {
    return respond(404, notFoundAutomation());
  }),
];
