import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  mailContract,
  type CreateMailDraftBatchInput,
  type LinkMailDraftInput,
} from "@okouai/api-contracts/contracts/mail";

import { getClientConfig, handleError } from "../core/client-factory";

export async function linkMailDraft(args: LinkMailDraftInput): Promise<{
  readonly mailDraftId: string;
  readonly mailDraftUrl: string;
}> {
  const config = await getClientConfig();
  const client = initClient(mailContract, config);
  const result = await client.linkDraft({
    body: args,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to link email draft");
}

export async function createMailDraftBatch(
  args: CreateMailDraftBatchInput,
): Promise<{
  readonly batchId: string;
  readonly batchUrl: string;
}> {
  const config = await getClientConfig();
  const client = initClient(mailContract, config);
  const result = await client.createBatch({
    body: args,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to prepare the batch email review");
}
