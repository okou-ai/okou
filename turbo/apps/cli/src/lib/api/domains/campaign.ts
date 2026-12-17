import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  campaignContract,
  type AddCampaignContactsInput,
  type AddCampaignContactsResponse,
  type CampaignContact,
  type CampaignEmail,
  type CampaignEmailStrategyResponse,
  type CampaignResponse,
  type CreateCampaignEmailStrategyInput,
  type CreateCampaignInput,
  type CreatePeopleFormInput,
  type LinkCampaignThreadResponse,
  type ListCampaignEmailsQuery,
  type ListCampaignEmailsResponse,
  type ListCampaignSenderConnectorsResponse,
  type ListCampaignsQuery,
  type ListCampaignsResponse,
  type MergeCampaignInput,
  type MergeCampaignResponse,
  type PeopleFormResponse,
  type UpdateCampaignContactInput,
  type UpdateCampaignEmailInput,
  type UpdateCampaignEmailStrategyInput,
  type UpdateCampaignInput,
  type UpsertCampaignEmailsInput,
} from "@okouai/api-contracts/contracts/campaign";

import { getClientConfig, handleError } from "../core/client-factory";

async function campaignClient() {
  const config = await getClientConfig();
  return initClient(campaignContract, config);
}

export async function createPeopleForm(
  body: CreatePeopleFormInput,
): Promise<PeopleFormResponse> {
  const client = await campaignClient();
  const result = await client.createForm({ body });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to create criteria form");
}

export async function getPeopleForm(
  formId: string,
): Promise<PeopleFormResponse> {
  const client = await campaignClient();
  const result = await client.getForm({ params: { formId } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read criteria form");
}

export async function listCampaignSenderConnectors(): Promise<ListCampaignSenderConnectorsResponse> {
  const client = await campaignClient();
  const result = await client.listSenderConnectors({});
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to list sender mail connectors");
}

export async function createCampaignEmailStrategy(
  body: CreateCampaignEmailStrategyInput,
): Promise<CampaignEmailStrategyResponse> {
  const client = await campaignClient();
  const result = await client.createEmailStrategy({ body });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to create campaign email strategy");
}

export async function getCampaignEmailStrategy(
  strategyId: string,
): Promise<CampaignEmailStrategyResponse> {
  const client = await campaignClient();
  const result = await client.getEmailStrategy({ params: { strategyId } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read campaign email strategy");
}

export async function updateCampaignEmailStrategy(
  strategyId: string,
  body: UpdateCampaignEmailStrategyInput,
): Promise<CampaignEmailStrategyResponse> {
  const client = await campaignClient();
  const result = await client.updateEmailStrategy({
    params: { strategyId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to update campaign email strategy");
}

export async function listCampaigns(
  query: ListCampaignsQuery = {},
): Promise<ListCampaignsResponse> {
  const client = await campaignClient();
  const result = await client.listCampaigns({ query });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to list campaigns");
}

export async function createCampaign(
  body: CreateCampaignInput,
): Promise<CampaignResponse> {
  const client = await campaignClient();
  const result = await client.createCampaign({ body });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to create campaign");
}

export async function getCampaign(
  campaignId: string,
): Promise<CampaignResponse> {
  const client = await campaignClient();
  const result = await client.getCampaign({ params: { campaignId } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read campaign");
}

export async function updateCampaign(
  campaignId: string,
  body: UpdateCampaignInput,
): Promise<CampaignResponse> {
  const client = await campaignClient();
  const result = await client.updateCampaign({
    params: { campaignId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to update campaign");
}

export async function linkCampaignThread(
  campaignId: string,
  threadId: string,
): Promise<LinkCampaignThreadResponse> {
  const client = await campaignClient();
  const result = await client.linkCampaignThread({
    params: { campaignId },
    body: { threadId },
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to link campaign to chat thread");
}

export async function mergeCampaign(
  campaignId: string,
  body: MergeCampaignInput,
): Promise<MergeCampaignResponse> {
  const client = await campaignClient();
  const result = await client.mergeCampaign({
    params: { campaignId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to merge campaign");
}

export async function addCampaignContacts(
  campaignId: string,
  body: AddCampaignContactsInput,
): Promise<AddCampaignContactsResponse> {
  const client = await campaignClient();
  const result = await client.addContacts({
    params: { campaignId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to add campaign contacts");
}

export async function updateCampaignContact(
  campaignId: string,
  contactId: string,
  body: UpdateCampaignContactInput,
): Promise<{ readonly contact: CampaignContact }> {
  const client = await campaignClient();
  const result = await client.updateContact({
    params: { campaignId, contactId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to update campaign contact");
}

export async function deleteCampaignContact(
  campaignId: string,
  contactId: string,
): Promise<void> {
  const client = await campaignClient();
  const result = await client.deleteContact({
    params: { campaignId, contactId },
  });
  if (result.status === 204) {
    return;
  }
  handleError(result, "Failed to delete campaign contact");
}

export async function listCampaignEmails(
  campaignId: string,
  query: ListCampaignEmailsQuery = {},
): Promise<ListCampaignEmailsResponse> {
  const client = await campaignClient();
  const result = await client.listEmails({
    params: { campaignId },
    query,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to list campaign emails");
}

export async function upsertCampaignEmails(
  campaignId: string,
  body: UpsertCampaignEmailsInput,
): Promise<ListCampaignEmailsResponse> {
  const client = await campaignClient();
  const result = await client.upsertEmails({
    params: { campaignId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to save campaign emails");
}

export async function updateCampaignEmail(
  campaignId: string,
  emailId: string,
  body: UpdateCampaignEmailInput,
): Promise<{ readonly email: CampaignEmail }> {
  const client = await campaignClient();
  const result = await client.updateEmail({
    params: { campaignId, emailId },
    body,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to update campaign email");
}
