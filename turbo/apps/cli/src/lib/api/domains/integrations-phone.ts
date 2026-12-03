import {
  initClient,
  validateResponse,
} from "@okouai/api-contracts/contracts/trpc-contract";
import { readAgentPhoneRateLimit } from "./agentphone-rate-limit";
import {
  integrationsAgentPhoneContract,
  type AgentPhoneGroupHistoryQuery,
  type AgentPhoneGroupListQuery,
  type SendAgentPhoneGroupMessageBody,
} from "@okouai/api-contracts/contracts/integrations-agentphone";
import {
  integrationsPhoneMessageContract,
  integrationsPhoneUploadCompleteContract,
  integrationsPhoneUploadInitContract,
  PHONE_UPLOAD_RATE_LIMIT_STATUS_HEADER,
  type PhoneUploadCompleteBody,
  type PhoneUploadCompleteResponse,
  type PhoneUploadInitBody,
  type PhoneUploadSendError,
  type PhoneUploadInitResponse,
  type SendPhoneMessageBody,
  type SendPhoneMessageResponse,
  type SendPhoneReactionBody,
} from "@okouai/api-contracts/contracts/integrations";
import {
  getBaseUrl,
  getClientConfig,
  handleError,
} from "../core/client-factory";
import { downloadFileFromApi } from "../download-file-url";

interface DownloadPhoneFileResult {
  path: string;
  mimetype: string;
  size: number;
}

export async function listAgentPhoneGroups(query: AgentPhoneGroupListQuery) {
  const config = await getClientConfig();
  const client = initClient(integrationsAgentPhoneContract, config);
  const result = await client.listGroups({ query, headers: {} });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to list iMessage groups");
}

export async function readAgentPhoneGroupHistory(
  query: AgentPhoneGroupHistoryQuery,
) {
  const config = await getClientConfig();
  const client = initClient(integrationsAgentPhoneContract, config);
  const result = await client.groupHistory({ query, headers: {} });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to read iMessage group history");
}

export async function sendPhoneMessage(
  body: SendPhoneMessageBody,
): Promise<SendPhoneMessageResponse> {
  const config = await getClientConfig();
  const client = initClient(integrationsPhoneMessageContract, config);

  const result = await client.sendMessage({ body, headers: {} });

  if (result.status === 200) {
    return result.body;
  }

  if (result.status === 429) {
    throw new PhoneSendDeliveryError(
      readAgentPhoneRateLimit(result.body),
      result.status,
    );
  }
  handleError(result, "Failed to send phone message");
}

export async function sendAgentPhoneGroupMessage(
  body: SendAgentPhoneGroupMessageBody,
) {
  const config = await getClientConfig();
  const client = initClient(integrationsAgentPhoneContract, config);
  const result = await client.groupMessage({ body, headers: {} });
  if (result.status === 200) {
    return result.body;
  }
  if (result.status === 429) {
    throw new PhoneSendDeliveryError(
      readAgentPhoneRateLimit(result.body),
      result.status,
    );
  }
  handleError(result, "Failed to send iMessage group message");
}

export async function sendPhoneReaction(body: SendPhoneReactionBody) {
  const config = await getClientConfig();
  const client = initClient(integrationsPhoneMessageContract, config);
  const result = await client.sendReaction({ body, headers: {} });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to add iMessage reaction");
}

export async function initPhoneFileUpload(
  body: PhoneUploadInitBody,
): Promise<PhoneUploadInitResponse> {
  const config = await getClientConfig();
  const client = initClient(integrationsPhoneUploadInitContract, config);

  const result = await client.init({ body, headers: {} });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to initialize phone file upload");
}

export class PhoneSendDeliveryError extends Error {
  constructor(
    readonly result: PhoneUploadSendError,
    readonly status?: number,
  ) {
    super(
      status === 429 ? `429: ${result.error.message}` : result.error.message,
    );
  }
}

function unknownPhoneUploadOutcome(status?: number) {
  return new PhoneSendDeliveryError(
    {
      error: {
        code: "PHONE_UPLOAD_OUTCOME_UNKNOWN",
        message:
          "No valid upload completion receipt was received. Delivery is unknown. Do not automatically resend the file or caption.",
      },
      delivery: "unknown",
    },
    status,
  );
}

export async function completePhoneFileUpload(
  body: PhoneUploadCompleteBody & { groupId?: string },
): Promise<PhoneUploadCompleteResponse> {
  const config = await getClientConfig();
  const client = initClient(integrationsPhoneUploadCompleteContract, {
    ...config,
    baseHeaders: {
      ...config.baseHeaders,
      [PHONE_UPLOAD_RATE_LIMIT_STATUS_HEADER]: "429",
    },
  });

  const request = body.groupId
    ? client.completeGroup({
        body: { ...body, groupId: body.groupId },
        headers: {},
      })
    : client.complete({ body, headers: {} });
  let result: Awaited<typeof request>;
  try {
    const response = await request;
    // Handle a gateway 429 before validating the API-specific response shape.
    result =
      response.status === 429
        ? response
        : validateResponse({
            appRoute: body.groupId
              ? integrationsPhoneUploadCompleteContract.completeGroup
              : integrationsPhoneUploadCompleteContract.complete,
            response,
          });
  } catch {
    throw unknownPhoneUploadOutcome();
  }

  if (result.status === 200) {
    return result.body;
  }

  if (result.status === 429) {
    throw new PhoneSendDeliveryError(
      readAgentPhoneRateLimit(result.body),
      result.status,
    );
  }
  if (
    (result.status === 400 || result.status === 502) &&
    result.body.delivery
  ) {
    throw new PhoneSendDeliveryError(result.body, result.status);
  }
  // A gateway can return statuses outside the API contract before we get a receipt.
  const httpStatus: number = result.status;
  if (httpStatus === 408 || httpStatus >= 500) {
    throw unknownPhoneUploadOutcome(httpStatus);
  }
  handleError(result, "Failed to complete phone file upload");
}

/**
 * Download an AgentPhone media attachment to a local path.
 */
export async function downloadPhoneFile(
  fileId: string,
  outPath: string,
): Promise<DownloadPhoneFileResult> {
  const url = new URL(
    "/api/integrations/phone/download-file",
    await getBaseUrl(),
  );
  url.searchParams.set("file_id", fileId);
  return downloadFileFromApi(url, outPath, { maxBytes: 100 * 1024 * 1024 });
}
