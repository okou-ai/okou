import {
  walletCallbackContract,
  walletContract,
  walletUserContract,
} from "@okouai/api-contracts/contracts/wallet";
import { command, computed, type Command, type Computed } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { LinkWalletError } from "../services/link-wallet-provider.service";
import { walletTransactions$ } from "../services/link-wallet-transactions.service";
import { walletApprovalStatus$ } from "../services/link-wallet-approval-status.service";
import {
  completeWalletOAuth$,
  createWalletSpend$,
  disconnectWallet$,
  getWalletSpend$,
  getWalletSpendCredentials$,
  startWalletOAuth$,
  walletRunOwner$,
  walletStatus$,
  walletSettingsStatus$,
  walletConnectStatus$,
  listWalletSpends$,
  readWallet$,
  type WalletOwner,
} from "../services/link-wallet.service";
import { settle, tapError } from "../utils";
import { waitUntil } from "../context/wait-until";
import { logger } from "../../lib/log";
import { startLinkApprovalWorkflow } from "../services/link-approval-config.service";
import type { LinkWalletReadRequest } from "../external/link-wallet-client";

// Payment-capable runs may also inspect their wallet. Read access alone never
// authorizes payment operations, which continue to require wallet:write.
const readOwner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  if (
    auth.tokenType !== "agent" ||
    !auth.capabilities.some((capability) => {
      return capability === "wallet:read" || capability === "wallet:write";
    })
  ) {
    throw new LinkWalletError(
      403,
      "MISSING_CAPABILITY",
      "This operation requires wallet:read",
    );
  }
  return await get(walletRunOwner$);
});

const userOwner$ = computed((get): WalletOwner => {
  const { orgId, userId } = get(organizationAuthContext$);
  return { orgId, userId };
});

function walletError(error: unknown) {
  if (!(error instanceof LinkWalletError)) {
    throw error;
  }
  return {
    status: error.status,
    body: { error: { code: error.code, message: error.message } },
  };
}

function walletRoute<Owner, Result>(
  options: {
    readonly owner$: Computed<Owner | Promise<Owner>>;
    readonly noStore?: boolean;
  },
  run$: Command<Promise<Result>, [Owner, AbortSignal]>,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    if (options.noStore) {
      set(setResHeader$, "Cache-Control", "no-store");
    }
    const result = await settle(
      (async () => {
        const owner = await get(options.owner$);
        signal.throwIfAborted();
        return await set(run$, owner, signal);
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (!result.ok) {
      return walletError(result.error);
    }
    const value = result.value;
    return value instanceof Response ||
      (typeof value === "object" &&
        value !== null &&
        "status" in value &&
        "body" in value)
      ? value
      : { status: 200 as const, body: value };
  });
}

function transactionsReadRequest(query: {
  readonly limit?: number;
  readonly startingAfter?: string;
  readonly startDate?: string;
  readonly endDate?: string;
  readonly category?: string;
}): LinkWalletReadRequest {
  return {
    operation: "transactions_read",
    query: {
      limit: query.limit ?? 20,
      starting_after: query.startingAfter,
      start_date: query.startDate,
      end_date: query.endDate,
      category: query.category,
    },
  };
}

function walletReadRoute<Owner extends WalletOwner, Parsed>(
  owner$: Computed<Owner | Promise<Owner>>,
  request: LinkWalletReadRequest | Computed<LinkWalletReadRequest>,
  schema: { readonly parse: (value: unknown) => Parsed },
) {
  return walletRoute<Owner, Parsed>(
    { owner$, noStore: true },
    command(async ({ get, set }, owner: Owner, signal: AbortSignal) => {
      const readRequest = "read" in request ? get(request) : request;
      const value = await set(readWallet$, owner, readRequest, signal);
      return schema.parse(value);
    }),
  );
}

const connectBody$ = bodyResultOf(walletContract.connect);
const spendListQuery$ = queryOf(walletContract.listSpends);
const transactionsQuery$ = queryOf(walletContract.transactions);
const userActivityQuery$ = queryOf(walletUserContract.activity);
const paymentMethodParams$ = pathParamsOf(walletContract.paymentMethod);
const createBody$ = bodyResultOf(walletContract.createSpend);
const getParams$ = pathParamsOf(walletContract.getSpend);
const cancelParams$ = pathParamsOf(walletContract.cancelSpend);
const credentialsParams$ = pathParamsOf(walletContract.spendCredentials);
const callbackQuery$ = queryOf(walletCallbackContract.callback);
const userConnectBody$ = bodyResultOf(walletUserContract.connect);
const connectStatusBody$ = bodyResultOf(walletUserContract.connectStatus);
const spendStatusBody$ = bodyResultOf(walletUserContract.spendStatus);

const spendStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const input = await get(spendStatusBody$);
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const body = await set(
    walletApprovalStatus$,
    get(organizationAuthContext$),
    input.data,
    signal,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const connectStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  const input = await get(connectStatusBody$);
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const body = await set(
    walletConnectStatus$,
    get(userOwner$),
    input.data.state,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const status$ = walletRoute(
  { owner$: readOwner$, noStore: true },
  command(async ({ get }) => {
    return await get(walletStatus$);
  }),
);
const connect$ = walletRoute(
  { owner$: readOwner$, noStore: true },
  command(async ({ get, set }, owner: WalletOwner, signal: AbortSignal) => {
    const input = await get(connectBody$);
    signal.throwIfAborted();
    if (!input.ok) {
      return input.response;
    }
    const auth = get(organizationAuthContext$);
    if (
      auth.tokenType !== "agent" ||
      !auth.capabilities.includes("wallet:write")
    ) {
      throw new LinkWalletError(
        403,
        "MISSING_CAPABILITY",
        "Connecting Link requires wallet:write; wallet:read only permits reads using existing consent",
      );
    }
    return await set(startWalletOAuth$, owner, signal);
  }),
);
const disconnect$ = walletRoute(
  { owner$: readOwner$, noStore: true },
  disconnectWallet$,
);
const userStatus$ = walletRoute(
  { owner$: userOwner$, noStore: true },
  command(async ({ set }, _owner: WalletOwner, signal: AbortSignal) => {
    return await set(walletSettingsStatus$, signal);
  }),
);
const userTransactions$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(walletTransactions$);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});
const userActivity$ = walletReadRoute(
  userOwner$,
  computed((get) => {
    return transactionsReadRequest(get(userActivityQuery$));
  }),
  walletUserContract.activity.responses[200],
);
const userPaymentMethods$ = walletReadRoute(
  userOwner$,
  { operation: "payment_methods_read" },
  walletUserContract.paymentMethods.responses[200],
);
const userConnect$ = walletRoute(
  { owner$: userOwner$ },
  command(async ({ get, set }, owner: WalletOwner, signal: AbortSignal) => {
    const input = await get(userConnectBody$);
    signal.throwIfAborted();
    if (!input.ok) {
      return input.response;
    }
    return await set(startWalletOAuth$, owner, signal);
  }),
);
const userDisconnect$ = walletRoute({ owner$: userOwner$ }, disconnectWallet$);
const createSpend$ = walletRoute(
  { owner$: walletRunOwner$ },
  command(
    async (
      { get, set },
      owner: typeof walletRunOwner$ extends Computed<Promise<infer O>>
        ? O
        : never,
      signal: AbortSignal,
    ) => {
      const input = await get(createBody$);
      signal.throwIfAborted();
      if (!input.ok) {
        return input.response;
      }
      const spend = await set(createWalletSpend$, owner, input.data, signal);
      signal.throwIfAborted();
      if (
        spend.autoContinue &&
        ["wait_for_user", "retrieve_credentials"].includes(spend.nextAction)
      ) {
        waitUntil(
          "start_link_approval_workflow",
          tapError(
            startLinkApprovalWorkflow(
              {
                spendId: spend.id,
                deadline: spend.expiresAt,
              },
              signal,
            ),
            (error) => {
              logger("LinkApproval").warn(
                "Workflow start will be repaired by cron",
                { spendId: spend.id, error },
              );
            },
          ),
        );
      }
      return spend;
    },
  ),
);
const getSpend$ = walletRoute(
  { owner$: readOwner$, noStore: true },
  command(
    async (
      { get, set },
      owner: typeof readOwner$ extends Computed<Promise<infer O>> ? O : never,
      signal: AbortSignal,
    ) => {
      return await set(
        getWalletSpend$,
        owner,
        get(getParams$).id,
        false,
        signal,
      );
    },
  ),
);
const cancelSpend$ = walletRoute(
  { owner$: walletRunOwner$ },
  command(
    async (
      { get, set },
      owner: typeof walletRunOwner$ extends Computed<Promise<infer O>>
        ? O
        : never,
      signal: AbortSignal,
    ) => {
      return await set(
        getWalletSpend$,
        owner,
        get(cancelParams$).id,
        true,
        signal,
      );
    },
  ),
);
const spendCredentials$ = walletRoute(
  { owner$: walletRunOwner$, noStore: true },
  command(
    async (
      { get, set },
      owner: typeof walletRunOwner$ extends Computed<Promise<infer O>>
        ? O
        : never,
      signal: AbortSignal,
    ) => {
      const value = await set(
        getWalletSpendCredentials$,
        owner,
        get(credentialsParams$).id,
        signal,
      );
      // Deliver a file: the Runner omits binary download bodies from network logs,
      // including when diagnostic body capture is enabled. Never serve this as JSON.
      return new Response(JSON.stringify(value), {
        headers: {
          "Content-Type": "application/octet-stream",
          "Content-Disposition":
            'attachment; filename="link-payment-credentials.json"',
          "Cache-Control": "no-store",
          "X-Content-Type-Options": "nosniff",
        },
      });
    },
  ),
);
const callback$ = walletRoute(
  { owner$: userOwner$ },
  command(async ({ get, set }, owner: WalletOwner, signal: AbortSignal) => {
    return await set(
      completeWalletOAuth$,
      { ...owner, ...get(callbackQuery$) },
      signal,
    );
  }),
);
const listSpends$ = walletRoute(
  { owner$: readOwner$, noStore: true },
  command(
    async (
      { get, set },
      owner: typeof readOwner$ extends Computed<Promise<infer O>> ? O : never,
      signal: AbortSignal,
    ) => {
      const value = await set(
        listWalletSpends$,
        owner,
        get(spendListQuery$),
        signal,
      );
      return walletContract.listSpends.responses[200].parse(value);
    },
  ),
);
const transactions$ = walletReadRoute(
  readOwner$,
  computed((get) => {
    return transactionsReadRequest(get(transactionsQuery$));
  }),
  walletContract.transactions.responses[200],
);
const paymentMethods$ = walletReadRoute(
  readOwner$,
  { operation: "payment_methods_read" },
  walletContract.paymentMethods.responses[200],
);
const paymentMethod$ = walletReadRoute(
  readOwner$,
  computed((get) => {
    return {
      operation: "payment_method_read",
      id: get(paymentMethodParams$).id,
    };
  }),
  walletContract.paymentMethod.responses[200],
);
const userInfo$ = walletReadRoute(
  readOwner$,
  { operation: "user_info_read" },
  walletContract.userInfo.responses[200],
);

const readAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  acceptAnySandboxCapability: true,
  accept: ["agent"],
} as const;
const agentAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "wallet:write",
  accept: ["agent"],
} as const;
const userAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

export const walletRoutes: readonly RouteEntry[] = [
  {
    route: walletUserContract.paymentMethods,
    handler: authRoute(userAuth, userPaymentMethods$),
  },
  {
    route: walletUserContract.spendStatus,
    handler: authRoute(userAuth, spendStatus$),
  },
  {
    route: walletUserContract.activity,
    handler: authRoute(userAuth, userActivity$),
  },
  {
    route: walletUserContract.transactions,
    handler: authRoute(userAuth, userTransactions$),
  },
  {
    route: walletUserContract.status,
    handler: authRoute(userAuth, userStatus$),
  },
  {
    route: walletUserContract.connect,
    handler: authRoute(userAuth, userConnect$),
  },
  {
    route: walletUserContract.disconnect,
    handler: authRoute(userAuth, userDisconnect$),
  },
  {
    route: walletContract.listSpends,
    handler: authRoute(readAuth, listSpends$),
  },
  {
    route: walletContract.transactions,
    handler: authRoute(readAuth, transactions$),
  },
  {
    route: walletContract.paymentMethods,
    handler: authRoute(readAuth, paymentMethods$),
  },
  {
    route: walletContract.paymentMethod,
    handler: authRoute(readAuth, paymentMethod$),
  },
  { route: walletContract.userInfo, handler: authRoute(readAuth, userInfo$) },
  {
    route: walletUserContract.connectStatus,
    handler: authRoute(userAuth, connectStatus$),
  },
  { route: walletContract.status, handler: authRoute(readAuth, status$) },
  { route: walletContract.connect, handler: authRoute(readAuth, connect$) },
  {
    route: walletContract.disconnect,
    handler: authRoute(readAuth, disconnect$),
  },
  {
    route: walletContract.createSpend,
    handler: authRoute(agentAuth, createSpend$),
  },
  { route: walletContract.getSpend, handler: authRoute(readAuth, getSpend$) },
  {
    route: walletContract.cancelSpend,
    handler: authRoute(agentAuth, cancelSpend$),
  },
  {
    route: walletContract.spendCredentials,
    handler: authRoute(agentAuth, spendCredentials$),
  },
  // Register this literal before the generic /connectors/:connectorSlug/callback.
  {
    route: walletCallbackContract.callback,
    handler: authRoute(userAuth, callback$),
  },
];
