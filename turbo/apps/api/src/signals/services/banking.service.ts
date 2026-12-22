import { createHash } from "node:crypto";

import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  authorizeBankingAccess$,
  recordBankingAudit$,
  type BankingAuth,
  type BankingAccountRow,
} from "./banking-access.service";
import type {
  BankingAccount,
  BankingAccountsResponse,
  BankingBalance,
  BankingBalancesRequest,
  BankingBalancesResponse,
  BankingTransaction,
  BankingTransactionsRequest,
  BankingTransactionsResponse,
} from "@okouai/api-contracts/contracts/banking";

import { command, type Command } from "ccstate";

import { env } from "../../lib/env";
import { now } from "../../lib/time";

import { writeDb$ } from "../external/db";
import {
  readProviderToken$,
  storeProviderToken$,
} from "../external/provider-response-cache";
import { settle, safeJsonParse } from "../utils";

const APP_TOKEN_REFRESH_MS = 90 * 60 * 1000;
const FINICITY_BASE_URL = "https://api.finicity.com";
const PROVIDER = "finicity";

interface BankingGatewayArgs<TBody> {
  readonly auth: BankingAuth;
  readonly body: TBody;
}

type ErrorStatus = 400 | 403 | 502 | 503;

export interface BankingErrorResponse {
  readonly status: ErrorStatus;
  readonly body: {
    readonly error: {
      readonly message: string;
      readonly code: string;
    };
  };
}

function errorResponse(
  status: ErrorStatus,
  code: string,
  message: string,
): BankingErrorResponse {
  return { status, body: { error: { code, message } } };
}

function badRequest(message: string): BankingErrorResponse {
  return errorResponse(400, "BAD_REQUEST", message);
}

function forbidden(message: string) {
  return errorResponse(403, "BANKING_ACCESS_DENIED", message);
}

function badGateway(message: string, code = "FINICITY_ERROR") {
  return errorResponse(502, code, message);
}

function serviceUnavailable(message: string) {
  return errorResponse(503, "NOT_CONFIGURED", message);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function stringValue(value: unknown): string | null {
  return typeof value === "string" && value.length > 0 ? value : null;
}

function nullableString(value: unknown): string | null {
  if (typeof value === "string") {
    return value;
  }
  if (typeof value === "number" && Number.isFinite(value)) {
    return String(value);
  }
  return null;
}

function nullableNumber(value: unknown): number | null {
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

async function readResponseBody(response: Response): Promise<unknown> {
  const text = await response.text();
  if (!text) {
    return null;
  }

  const parsed = safeJsonParse(text);
  return parsed === undefined ? text : parsed;
}

function finicityErrorMessage(body: unknown): string {
  if (isRecord(body)) {
    if (typeof body.message === "string") {
      return body.message;
    }
    const error = body.error;
    if (isRecord(error) && typeof error.message === "string") {
      return error.message;
    }
    if (typeof body.code === "string") {
      return `Finicity request failed with code ${body.code}`;
    }
  }
  if (typeof body === "string" && body.trim()) {
    return body;
  }
  return "Finicity request failed";
}

function finicityCredentials():
  | {
      readonly appKey: string;
      readonly appSecret: string;
      readonly partnerId: string;
    }
  | BankingErrorResponse {
  const appKey = env("FINICITY_APP_KEY");
  const appSecret = env("FINICITY_APP_SECRET");
  const partnerId = env("FINICITY_PARTNER_ID");
  if (!appKey || !appSecret || !partnerId) {
    return serviceUnavailable("Finicity app credentials are not configured");
  }
  return { appKey, appSecret, partnerId };
}

async function fetchFinicityRaw(
  url: string,
  init: RequestInit,
  acceptedStatuses: readonly [number, ...number[]],
): Promise<Response> {
  const acceptedResponse = await settle(
    accept(fetch(url, init), acceptedStatuses),
  );
  if (acceptedResponse.ok) {
    return acceptedResponse.value;
  }
  if (
    acceptedResponse.error instanceof HttpStatusError &&
    acceptedResponse.error.status >= 300
  ) {
    return acceptedResponse.error.response;
  }
  throw acceptedResponse.error;
}

const finicityAppToken$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<string | BankingErrorResponse> => {
    const credentials = finicityCredentials();
    if ("status" in credentials) {
      return credentials;
    }
    // The copy outlives a deployment. A rotated key or secret needs its own token.
    const credentialDigest = createHash("sha256")
      .update(JSON.stringify([credentials.appKey, credentials.appSecret]))
      .digest("hex");
    const cacheKey = `finicity:${credentials.partnerId}:${credentialDigest}`;
    const cached = await set(readProviderToken$, cacheKey, signal);
    signal.throwIfAborted();
    if (cached !== undefined) {
      return cached;
    }

    const response = await fetchFinicityRaw(
      `${FINICITY_BASE_URL}/aggregation/v2/partners/authentication`,
      {
        method: "POST",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/json",
          "Finicity-App-Key": credentials.appKey,
        },
        body: JSON.stringify({
          partnerId: credentials.partnerId,
          partnerSecret: credentials.appSecret,
        }),
      },
      [200],
    );
    signal.throwIfAborted();
    const body = await readResponseBody(response);
    signal.throwIfAborted();
    if (!response.ok) {
      return badGateway(finicityErrorMessage(body), "FINICITY_AUTH_FAILED");
    }
    if (!isRecord(body) || typeof body.token !== "string") {
      return badGateway("Finicity authentication returned an invalid response");
    }

    await set(
      storeProviderToken$,
      {
        key: cacheKey,
        token: body.token,
        expiresAt: new Date(now() + APP_TOKEN_REFRESH_MS),
      },
      signal,
    );
    return body.token;
  },
);

export const fetchFinicityJson$ = command(
  async (
    { set },
    request: {
      readonly path: string;
      readonly method?: "GET" | "POST";
      readonly body?: unknown;
    },
    signal: AbortSignal,
  ): Promise<unknown | BankingErrorResponse> => {
    const credentials = finicityCredentials();
    if ("status" in credentials) {
      return credentials;
    }
    const appToken = await set(finicityAppToken$, signal);
    signal.throwIfAborted();
    if (typeof appToken !== "string") {
      return appToken;
    }

    const response = await fetchFinicityRaw(
      `${FINICITY_BASE_URL}${request.path}`,
      {
        method: request.method ?? "GET",
        headers: {
          Accept: "application/json",
          ...(request.body === undefined
            ? {}
            : { "Content-Type": "application/json" }),
          "Finicity-App-Key": credentials.appKey,
          "Finicity-App-Token": appToken,
        },
        ...(request.body === undefined
          ? {}
          : { body: JSON.stringify(request.body) }),
      },
      [200, 201, 202, 204],
    );
    signal.throwIfAborted();
    const body = await readResponseBody(response);
    signal.throwIfAborted();
    return response.ok ? body : badGateway(finicityErrorMessage(body));
  },
);

function finicityCollection(
  body: unknown,
  key: "accounts" | "transactions",
): readonly Record<string, unknown>[] {
  if (!isRecord(body)) {
    return [];
  }
  const items = body[key];
  return Array.isArray(items) ? items.filter(isRecord) : [];
}

function providerRecordId(record: Record<string, unknown>): string | null {
  return nullableString(record.id);
}

function toBankingAccount(
  row: BankingAccountRow,
  providerAccount: Record<string, unknown> | undefined,
): BankingAccount {
  return {
    id: row.providerAccountId,
    name: stringValue(providerAccount?.name) ?? row.displayName,
    institutionName: row.institutionName,
    type: stringValue(providerAccount?.type) ?? row.accountType,
    last4:
      nullableString(providerAccount?.realAccountNumberLast4) ??
      row.accountNumberLast4,
    status: stringValue(providerAccount?.status),
    currency: stringValue(providerAccount?.currency),
  };
}

function toBankingBalance(
  row: BankingAccountRow,
  providerAccount: Record<string, unknown>,
): BankingBalance {
  return {
    accountId: row.providerAccountId,
    name: stringValue(providerAccount.name) ?? row.displayName,
    type: stringValue(providerAccount.type) ?? row.accountType,
    balance: nullableNumber(providerAccount.balance),
    availableBalance: nullableNumber(providerAccount.availableBalance),
    currency: stringValue(providerAccount.currency),
    balanceDate: nullableNumber(providerAccount.balanceDate),
  };
}

function toBankingTransaction(
  accountId: string,
  transaction: Record<string, unknown>,
): BankingTransaction | null {
  const id = providerRecordId(transaction);
  if (!id) {
    return null;
  }
  return {
    id,
    accountId,
    amount: nullableNumber(transaction.amount),
    description: stringValue(transaction.description),
    memo: stringValue(transaction.memo),
    postedDate: nullableNumber(transaction.postedDate),
    transactionDate: nullableNumber(transaction.transactionDate),
    status: stringValue(transaction.status),
    categorization: stringValue(transaction.categorization),
    merchant: stringValue(transaction.merchant),
  };
}

function accountById(
  accounts: readonly Record<string, unknown>[],
  accountId: string,
): Record<string, unknown> | undefined {
  return accounts.find((account) => {
    return providerRecordId(account) === accountId;
  });
}

function epochSecondsForDateOnly(value: string, endOfDay: boolean): number {
  const [yearRaw, monthRaw, dayRaw] = value.split("-");
  const year = Number(yearRaw);
  const month = Number(monthRaw);
  const day = Number(dayRaw);
  const seconds = Math.floor(Date.UTC(year, month - 1, day) / 1000);
  return endOfDay ? seconds + 86_399 : seconds;
}

type AuthorizedBankingAccess = Extract<
  Awaited<ReturnType<(typeof authorizeBankingAccess$)["write"]>>,
  { readonly ok: true }
>["access"];

function createAuthorizedBankingReadCommand<TRequest, TResponse>(
  action: "accounts.read" | "balances.read" | "transactions.read",
  resolveAccountId: (body: TRequest) => string | undefined,
  load$: Command<
    Promise<TResponse | BankingErrorResponse>,
    [AuthorizedBankingAccess, TRequest, AbortSignal]
  >,
) {
  return command(
    async (
      { set },
      args: BankingGatewayArgs<TRequest>,
      signal: AbortSignal,
    ): Promise<
      { readonly status: 200; readonly body: TResponse } | BankingErrorResponse
    > => {
      set(writeDb$);
      const accountId = resolveAccountId(args.body);
      const auth = await set(
        authorizeBankingAccess$,
        args.auth,
        action,
        accountId,
      );
      signal.throwIfAborted();
      if (!auth.ok) {
        return auth.response;
      }
      if (accountId !== undefined && !auth.access.account) {
        return forbidden("Banking account is not active");
      }
      const body = await set(load$, auth.access, args.body, signal);
      signal.throwIfAborted();
      if (isBankingErrorResponse(body)) {
        return body;
      }
      await set(recordBankingAudit$, {
        orgId: args.auth.orgId,
        userId: args.auth.userId,
        runId: auth.access.runId,
        action,
        status: "allowed",
        connectionId: auth.access.connectionId,
        ...(accountId !== undefined ? { providerAccountId: accountId } : {}),
      });
      signal.throwIfAborted();
      return { status: 200 as const, body };
    },
  );
}

export const bankingAccounts$ = createAuthorizedBankingReadCommand<
  Record<string, never>,
  BankingAccountsResponse
>(
  "accounts.read",
  () => {
    return undefined;
  },
  command(
    async (
      { set },
      access: AuthorizedBankingAccess,
      _body: Record<string, never>,
      signal: AbortSignal,
    ): Promise<BankingAccountsResponse | BankingErrorResponse> => {
      if (access.accounts.length === 0) {
        return {
          operation: "accounts",
          provider: PROVIDER,
          accounts: [],
        };
      }
      const providerResult = await set(
        fetchFinicityJson$,
        {
          path: `/aggregation/v1/customers/${encodeURIComponent(
            access.providerCustomerId,
          )}/accounts`,
        },
        signal,
      );
      signal.throwIfAborted();
      if (isBankingErrorResponse(providerResult)) {
        return providerResult;
      }
      const allowedAccountIds = new Set(
        access.accounts.map((account) => {
          return account.providerAccountId;
        }),
      );
      const providerAccounts = finicityCollection(
        providerResult,
        "accounts",
      ).filter((account) => {
        const id = providerRecordId(account);
        return id !== null && allowedAccountIds.has(id);
      });
      return {
        operation: "accounts",
        provider: PROVIDER,
        accounts: access.accounts.map((row) => {
          return toBankingAccount(
            row,
            accountById(providerAccounts, row.providerAccountId),
          );
        }),
      };
    },
  ),
);

export const bankingBalances$ = createAuthorizedBankingReadCommand<
  BankingBalancesRequest,
  BankingBalancesResponse
>(
  "balances.read",
  (body) => {
    return body.accountId;
  },
  command(
    async (
      { set },
      access: AuthorizedBankingAccess,
      body: BankingBalancesRequest,
      signal: AbortSignal,
    ): Promise<BankingBalancesResponse | BankingErrorResponse> => {
      const providerResult = await set(
        fetchFinicityJson$,
        {
          path: `/aggregation/v1/customers/${encodeURIComponent(
            access.providerCustomerId,
          )}/accounts`,
        },
        signal,
      );
      signal.throwIfAborted();
      if (isBankingErrorResponse(providerResult)) {
        return providerResult;
      }
      const providerAccount = accountById(
        finicityCollection(providerResult, "accounts"),
        body.accountId,
      );
      if (!providerAccount || !access.account) {
        return badGateway(
          "Finicity account was not found",
          "FINICITY_NOT_FOUND",
        );
      }
      return {
        operation: "balances",
        provider: PROVIDER,
        balance: toBankingBalance(access.account, providerAccount),
      };
    },
  ),
);

export const bankingTransactions$ = createAuthorizedBankingReadCommand<
  BankingTransactionsRequest,
  BankingTransactionsResponse
>(
  "transactions.read",
  (body) => {
    return body.accountId;
  },
  command(
    async (
      { set },
      access: AuthorizedBankingAccess,
      body: BankingTransactionsRequest,
      signal: AbortSignal,
    ): Promise<BankingTransactionsResponse | BankingErrorResponse> => {
      const fromDate = epochSecondsForDateOnly(body.from, false);
      const toDate = epochSecondsForDateOnly(body.to, true);
      if (fromDate > toDate) {
        return badRequest("from must be before or equal to to");
      }
      const params = new URLSearchParams({
        fromDate: String(fromDate),
        toDate: String(toDate),
        start: "1",
        limit: String(body.limit),
        sort: "desc",
        includePending: "false",
      });
      const providerResult = await set(
        fetchFinicityJson$,
        {
          path: `/aggregation/v3/customers/${encodeURIComponent(
            access.providerCustomerId,
          )}/accounts/${encodeURIComponent(body.accountId)}/transactions?${params.toString()}`,
        },
        signal,
      );
      signal.throwIfAborted();
      if (isBankingErrorResponse(providerResult)) {
        return providerResult;
      }
      return {
        operation: "transactions",
        provider: PROVIDER,
        accountId: body.accountId,
        transactions: finicityCollection(
          providerResult,
          "transactions",
        ).flatMap((transaction) => {
          const mapped = toBankingTransaction(body.accountId, transaction);
          return mapped ? [mapped] : [];
        }),
      };
    },
  ),
);

export function isBankingErrorResponse(
  value: unknown,
): value is BankingErrorResponse {
  if (!isRecord(value)) {
    return false;
  }

  return (
    (value.status === 400 ||
      value.status === 403 ||
      value.status === 502 ||
      value.status === 503) &&
    isRecord(value.body) &&
    isRecord(value.body.error)
  );
}
