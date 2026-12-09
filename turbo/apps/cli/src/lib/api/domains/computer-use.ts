import {
  desktopShellContract,
  type DesktopShellPipeGrant,
  type DesktopShellRequest,
} from "@okouai/api-contracts/contracts/desktop-shell";
import {
  desktopShellAuthorizationContract,
  type DesktopShellAuthorization,
} from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import type {
  ComputerUseAuthorizationRequestCreateResponse,
  ComputerUseCommandCreateResponse,
  ComputerUseCommandResponse,
} from "@okouai/api-contracts/contracts/computer-use";
import {
  computerUseAuthorizationRequestsContract,
  computerUseCommandContract,
} from "@okouai/api-contracts/contracts/computer-use";
import {
  ApiRequestError,
  getBaseUrl,
  handleError,
} from "../core/client-factory";
import { getActiveToken } from "../config";
import { cliClientHeaderApi } from "../client-headers";

function buildHeaders(token?: string): Record<string, string> {
  const headers: Record<string, string> = {};
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  return headers;
}

async function getComputerUseClientConfig() {
  const baseUrl = (await getBaseUrl()).replace(/\/$/, "");
  const token = await getActiveToken();
  if (!token) {
    throw new ApiRequestError("Not authenticated", "UNAUTHORIZED", 401);
  }
  return {
    baseUrl,
    baseHeaders: buildHeaders(token),
    jsonQuery: false as const,
    api: cliClientHeaderApi,
  };
}

export async function getComputerUseCommand(
  commandId: string,
  signal: AbortSignal,
): Promise<ComputerUseCommandResponse> {
  const config = await getComputerUseClientConfig();
  const client = initClient(computerUseCommandContract, config);
  const result = await client.get({
    params: { commandId },
    fetchOptions: { signal },
  });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to get computer-use command");
}

export async function createComputerUseAuthorizationRequest(): Promise<ComputerUseAuthorizationRequestCreateResponse> {
  const config = await getComputerUseClientConfig();
  const client = initClient(computerUseAuthorizationRequestsContract, config);
  const result = await client.create({ body: {} });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to create computer-use authorization request");
}

export async function createDesktopShellCommand(
  body: DesktopShellRequest,
): Promise<ComputerUseCommandCreateResponse> {
  const client = initClient(
    desktopShellContract,
    await getComputerUseClientConfig(),
  );
  const result = await client.create({ body });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to submit Shell operation");
}

export async function createDesktopShellPipeGrant(body: {
  readonly hostId?: string;
  readonly port: number;
}): Promise<DesktopShellPipeGrant> {
  const client = initClient(
    desktopShellContract,
    await getComputerUseClientConfig(),
  );
  const result = await client.createPipe({ body });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to authorize pipe relay connection");
}

export async function requestDesktopShellAccess(
  reason: string,
  hostId?: string,
): Promise<DesktopShellAuthorization> {
  const client = initClient(
    desktopShellAuthorizationContract,
    await getComputerUseClientConfig(),
  );
  const result = await client.create({ body: { reason, hostId } });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to request Shell access");
}
