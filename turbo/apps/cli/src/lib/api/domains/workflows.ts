import { workflowTerms } from "../../workflow-terms";
import { GMAIL_MAILBOX_REQUIRED } from "@okouai/api-contracts/validators/gmail-trigger";
import {
  initClient,
  type ServerInferRequest,
  type ServerInferResponseBody,
} from "@okouai/api-contracts/contracts/trpc-contract";
import {
  workflowVisibilityContract,
  workflowsCollectionContract,
  workflowsDetailContract,
  workflowAutomationsContract,
  type WorkflowCreateRequest,
  type WorkflowUpdateRequest,
  type WorkflowDetailResponse,
  type WorkflowSummary,
  type WorkflowAccessUpdate,
  type WorkflowAccess,
} from "@okouai/api-contracts/contracts/workflows";
import { getClientConfig, handleError } from "../core/client-factory";

export type WorkflowAutomationCreateRequest = ServerInferRequest<
  typeof workflowAutomationsContract.create
>["body"];
export type WorkflowAutomationUpdateRequest = ServerInferRequest<
  typeof workflowAutomationsContract.update
>["body"];
export type WorkflowAutomationSummary = ServerInferResponseBody<
  typeof workflowAutomationsContract.get,
  200
>;
type WorkflowAutomationListEntry = ServerInferResponseBody<
  typeof workflowAutomationsContract.listWorkspace,
  200
>[number];

export async function listWorkflows(): Promise<WorkflowSummary[]> {
  const config = await getClientConfig();
  const client = initClient(workflowsCollectionContract, config);
  const result = await client.list({ query: { scope: "workspace" } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, `Failed to list ${workflowTerms.noun}s`);
}

export async function createWorkflow(
  body: WorkflowCreateRequest,
): Promise<WorkflowSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowsCollectionContract, config);
  const result = await client.create({ body });
  if (result.status === 201) return result.body;
  handleError(result, `Failed to create ${workflowTerms.noun} "${body.name}"`);
}

export async function getWorkflow(
  workflowId: string,
): Promise<WorkflowDetailResponse> {
  const config = await getClientConfig();
  const client = initClient(workflowsDetailContract, config);
  const result = await client.get({ params: { workflowId } });
  if (result.status === 200) return result.body;
  handleError(result, `${workflowTerms.label} "${workflowId}" not found`);
}

export async function updateWorkflow(
  workflowId: string,
  body: WorkflowUpdateRequest,
): Promise<WorkflowDetailResponse> {
  const config = await getClientConfig();
  const client = initClient(workflowsDetailContract, config);
  const result = await client.update({ params: { workflowId }, body });
  if (result.status === 200) return result.body;
  handleError(result, `Failed to update ${workflowTerms.noun} "${workflowId}"`);
}

export async function deleteWorkflow(workflowId: string): Promise<void> {
  const config = await getClientConfig();
  const client = initClient(workflowsDetailContract, config);
  const result = await client.delete({ params: { workflowId } });
  if (result.status === 204) return;
  handleError(result, `${workflowTerms.label} "${workflowId}" not found`);
}

export async function copyWorkflow(
  workflowId: string,
): Promise<WorkflowSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowsDetailContract, config);
  const result = await client.copy({
    params: { workflowId },
    body: {},
  });
  if (result.status === 201) return result.body;
  handleError(result, `Failed to copy ${workflowTerms.noun} "${workflowId}"`);
}

export async function listWorkflowAutomations(
  workflowId: string,
): Promise<readonly WorkflowAutomationSummary[]> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.list({ params: { workflowId } });
  if (result.status === 200) return result.body;
  handleError(
    result,
    `Failed to list automations for ${workflowTerms.noun} "${workflowId}"`,
  );
}

export async function listWorkspaceWorkflowAutomations(): Promise<
  readonly WorkflowAutomationListEntry[]
> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.listWorkspace({ headers: {} });
  if (result.status === 200) return result.body;
  handleError(result, `Failed to list ${workflowTerms.automation}s`);
}

export async function createWorkflowAutomation(
  workflowId: string,
  body: WorkflowAutomationCreateRequest,
  mailbox?: string,
) {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const gmail =
    body.kind === "event" &&
    (body.eventType === "gmail-new-message" ||
      body.eventType === "gmail-label-applied")
      ? body.eventConfig
      : undefined;
  if (mailbox !== undefined && !gmail)
    throw new Error("--gmail-mailbox only applies to Gmail automations");
  // Older APIs must not ignore a requested email and watch their default.
  const result =
    gmail && mailbox !== undefined
      ? await client.createForMailbox({
          params: { workflowId },
          body: { mailbox, eventConfig: gmail },
        })
      : await client.create({ params: { workflowId }, body });
  if (result.status === 201)
    return { kind: "created", automation: result.body } as const;
  if (
    gmail &&
    result.status === 400 &&
    result.body.error.code === GMAIL_MAILBOX_REQUIRED
  ) {
    return {
      kind: "review",
      config: gmail,
      message: result.body.error.message,
    } as const;
  }
  handleError(
    result,
    `Failed to add automation to ${workflowTerms.noun} "${workflowId}"`,
  );
}

export async function getWorkflowAutomation(
  id: string,
): Promise<WorkflowAutomationSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.get({ params: { id } });
  if (result.status === 200) return result.body;
  handleError(result, `${workflowTerms.automationLabel} "${id}" not found`);
}

export async function updateWorkflowAutomation(
  id: string,
  body: WorkflowAutomationUpdateRequest,
): Promise<WorkflowAutomationSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.update({ params: { id }, body });
  if (result.status === 200) return result.body;
  handleError(result, `Failed to update ${workflowTerms.automation} "${id}"`);
}

export async function deleteWorkflowAutomation(id: string): Promise<void> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.delete({ params: { id } });
  if (result.status === 204) return;
  handleError(result, `${workflowTerms.automationLabel} "${id}" not found`);
}

export async function enableWorkflowAutomation(
  id: string,
): Promise<WorkflowAutomationSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.enable({ params: { id } });
  if (result.status === 200) return result.body;
  handleError(result, `Failed to enable ${workflowTerms.automation} "${id}"`);
}

export async function disableWorkflowAutomation(
  id: string,
): Promise<WorkflowAutomationSummary> {
  const config = await getClientConfig();
  const client = initClient(workflowAutomationsContract, config);
  const result = await client.disable({ params: { id } });
  if (result.status === 200) return result.body;
  handleError(result, `Failed to disable ${workflowTerms.automation} "${id}"`);
}

export async function setWorkflowVisibility(
  workflowId: string,
  visibility: "public" | "private",
): Promise<WorkflowSummary> {
  const client = initClient(
    workflowVisibilityContract,
    await getClientConfig(),
  );
  const result =
    visibility === "public"
      ? await client.publish({ params: { workflowId } })
      : await client.demote({ params: { workflowId } });
  if (result.status === 200) return result.body;
  handleError(
    result,
    `Failed to ${visibility === "public" ? "publish" : "unpublish"} ${workflowTerms.noun} "${workflowId}"`,
  );
}

export async function getWorkflowAccess(
  workflowId: string,
): Promise<WorkflowAccess> {
  const client = initClient(
    workflowVisibilityContract,
    await getClientConfig(),
  );
  const result = await client.getAccess({ params: { workflowId } });
  if (result.status === 200) return result.body;
  handleError(
    result,
    `Failed to read access for ${workflowTerms.noun} "${workflowId}"`,
  );
}

export async function setWorkflowAccess(
  workflowId: string,
  body: WorkflowAccessUpdate,
): Promise<WorkflowAccess> {
  const client = initClient(
    workflowVisibilityContract,
    await getClientConfig(),
  );
  const result = await client.updateAccess({ params: { workflowId }, body });
  if (result.status === 200) return result.body;
  handleError(
    result,
    `Failed to change sharing for ${workflowTerms.noun} "${workflowId}"`,
  );
}
