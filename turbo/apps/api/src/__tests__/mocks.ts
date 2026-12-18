import type {
  CompleteMultipartUploadCommandInput,
  CreateMultipartUploadCommandInput,
  DeleteObjectsCommandInput,
  GetObjectCommandInput,
  HeadObjectCommandInput,
  ListObjectsV2CommandInput,
  PutObjectCommandInput,
  UploadPartCommandInput,
  S3Client as RealS3Client,
  S3ClientConfig,
} from "@aws-sdk/client-s3";
import type {
  BatchPublishFailureResult,
  BatchPublishSpec,
  BatchPublishSuccessResult,
  BatchResult,
  ClientOptions,
} from "ably";
import { ws } from "msw";
import type StripeSDK from "stripe";
import { vi, type Mock } from "vitest";
import {
  array,
  number,
  object,
  record,
  string,
  unknown as zUnknown,
} from "zod";

import { mockStripeClient } from "../signals/external/stripe-client";
import { settleIncludingAbort } from "../signals/utils";
import { apiTestStripeProduct } from "../test-fixtures/reward-catalog";
import {
  TEST_EXTENSION_TARGETS,
  browserExtensionBootstrap,
  browserExtensionBootstrapEvents,
  browserExtensionRequest,
  browserExtensionReply,
} from "./browser-extension";

type ClerkHttpEndpoint =
  "memberships" | "organization" | "users" | "invitations" | "roles";
type AsyncMock = Mock<(...args: unknown[]) => Promise<unknown>>;
type AblyBatchPublish = (
  spec: BatchPublishSpec,
) => Promise<
  BatchResult<BatchPublishSuccessResult | BatchPublishFailureResult>
>;
type BooleanMock = Mock<(...args: unknown[]) => boolean>;
type SignalTimerDelayOptions = { readonly signal?: AbortSignal };
type SignalTimerDelayMock = Mock<
  (ms: number, options?: SignalTimerDelayOptions) => Promise<void>
>;
type AbortSignalTimeoutMock = Mock<
  (milliseconds: number) => AbortSignal | undefined
>;
type SyncMock = Mock<(...args: unknown[]) => void>;
type UnknownMock = Mock<(...args: unknown[]) => unknown>;
type AxiomSdkConstructor = typeof import("@axiomhq/js").Axiom;
type AxiomTelemetryMode = (dataset?: string) => false | "sdk-stub" | "http";
type AxiomSdkClient = InstanceType<AxiomSdkConstructor>;
type AxiomSdkConstructorArguments = ConstructorParameters<AxiomSdkConstructor>;
type ResendConstructorArguments = ConstructorParameters<
  typeof import("resend").Resend
>;
type SlackWebClientConstructorArguments = ConstructorParameters<
  typeof import("@slack/web-api").WebClient
>;
type AxiomLoggerConstructorArguments = ConstructorParameters<
  typeof import("@axiomhq/logging").Logger
>;
type AxiomJSTransportConstructorArguments = ConstructorParameters<
  typeof import("@axiomhq/logging").AxiomJSTransport
>;

function resolveDefaultStripePrice(priceId: unknown): Promise<unknown> {
  return Promise.resolve({
    id: priceId,
    active: true,
    currency: "usd",
    type: "recurring",
    unit_amount: 4200,
    recurring: { interval: "month", interval_count: 1 },
    product: "prod_test_concurrency",
  });
}

interface AxiomSdkClientMock {
  readonly options: AxiomSdkConstructorArguments[0];
  readonly flush: Mock<AxiomSdkClient["flush"]>;
  readonly ingest: Mock<AxiomSdkClient["ingest"]>;
}
interface BrowserUseCdpCommand {
  readonly id: number;
  readonly method: string;
  readonly params: Record<string, unknown>;
  readonly sessionId?: string;
}
type BrowserUseCdpCommandMock = Mock<
  (command: BrowserUseCdpCommand) => unknown
>;
interface RequestOptionsLike {
  readonly agent?: boolean;
  readonly headers?: RequestInit["headers"];
  readonly method?: string;
  readonly signal?: AbortSignal;
}

type BoundedRequestCallback = (
  response: NodeJS.ReadableStream & {
    readonly headers: Record<string, string>;
    readonly statusCode: number;
    readonly statusMessage: string;
  },
) => void;

export interface SlackFixtureIdentity {
  readonly id: string;
  readonly team_id: string;
  readonly real_name: string;
  readonly profile: {
    readonly email?: string;
    readonly display_name: string;
  };
  readonly is_bot?: boolean;
}

export interface ApiTestMocks {
  readonly dns: {
    readonly resolve4: Mock<(hostname: string) => Promise<string[]>>;
    readonly resolve6: Mock<(hostname: string) => Promise<string[]>>;
  };
  readonly clerkRetryJitter: (value: number) => () => void;
  readonly abortSignal: {
    readonly timeout: AbortSignalTimeoutMock;
  };
  readonly axiom: {
    readonly useRealTelemetry: Mock<AxiomTelemetryMode>;
    readonly clientError: Mock<(error: Error) => void>;
    readonly clients: AxiomSdkClientMock[];
    readonly flush: AsyncMock;
    readonly ingest: BooleanMock;
    readonly sdkIngest: UnknownMock;
  };
  readonly axiomLogging: {
    readonly useRealTransport: Mock<() => boolean>;
    readonly debug: SyncMock;
    readonly info: SyncMock;
    readonly warn: SyncMock;
    readonly error: SyncMock;
    readonly flush: AsyncMock;
  };
  readonly console: {
    readonly capture: () => () => void;
    readonly log: SyncMock;
    readonly error: SyncMock;
    readonly warn: SyncMock;
  };
  readonly httpResponse: {
    /** Own the gap after body consumption, before the caller resumes. */
    readonly observeText: (observe: (text: string) => void) => () => void;
  };
  readonly ably: {
    readonly channelGet: Mock<(channelName: string) => void>;
    readonly batchPublish: Mock<AblyBatchPublish>;
    readonly useRealBatchPublish: Mock<() => boolean>;
    readonly useRealPublish: Mock<() => boolean>;
    readonly publish: AsyncMock;
    readonly presenceGet: AsyncMock;
    readonly createTokenRequest: AsyncMock;
  };
  readonly clerk: {
    readonly directoryHttp: Mock<(endpoint: ClerkHttpEndpoint) => boolean>;
    readonly sessions: { readonly getSession: AsyncMock };
    readonly authenticateRequest: AsyncMock;
    readonly verifyWebhook: AsyncMock;
    readonly organizations: {
      readonly createOrganization: AsyncMock;
      readonly createOrganizationInvitation: AsyncMock;
      readonly getOrganization: AsyncMock;
      readonly getOrganizationInvitationList: AsyncMock;
      readonly getOrganizationMembershipList: AsyncMock;
      readonly deleteOrganizationMembership: AsyncMock;
      readonly deleteOrganizationLogo: AsyncMock;
      readonly revokeOrganizationInvitation: AsyncMock;
      readonly deleteOrganization: AsyncMock;
      readonly updateOrganization: AsyncMock;
      readonly updateOrganizationMembership: AsyncMock;
      readonly updateOrganizationLogo: AsyncMock;
    };
    readonly users: {
      readonly createUser: AsyncMock;
      readonly getUser: AsyncMock;
      readonly getUserList: AsyncMock;
      readonly getOrganizationMembershipList: AsyncMock;
      readonly updateUserMetadata: AsyncMock;
    };
    readonly blocklistIdentifiers: {
      readonly getBlocklistIdentifierList: AsyncMock;
    };
  };
  readonly browserUseCdp: {
    readonly connect: Mock<(url: string) => void>;
    readonly command: BrowserUseCdpCommandMock;
  };
  readonly s3: {
    readonly send: AsyncMock;
    readonly useRealGetObject: Mock<() => boolean>;
    readonly useRealHeadAndDelete: Mock<() => boolean>;
    readonly useRealListObjects: Mock<() => boolean>;
    readonly useRealUploads: Mock<() => boolean>;
    readonly getSignedUrl: AsyncMock;
    readonly clientConfig: SyncMock;
    readonly requestConfig: SyncMock;
  };
  readonly resend: {
    readonly useRealClient: Mock<() => boolean>;
    readonly send: AsyncMock;
  };
  readonly signalTimers: {
    readonly delay: SignalTimerDelayMock;
  };
  readonly slack: {
    readonly useRealClient: Mock<() => boolean | "members">;
    readonly createClient: Mock<
      (...args: SlackWebClientConstructorArguments) => void
    >;
    readonly apiCall: AsyncMock;
    readonly chat: {
      readonly unfurl: AsyncMock;
      readonly getPermalink: AsyncMock;
      readonly postMessage: AsyncMock;
      readonly postEphemeral: AsyncMock;
    };
    readonly conversations: {
      readonly members: AsyncMock;
      readonly list: AsyncMock;
      readonly open: AsyncMock;
      readonly history: AsyncMock;
      readonly replies: AsyncMock;
    };
    readonly files: {
      readonly info: AsyncMock;
      readonly getUploadURLExternal: AsyncMock;
      readonly completeUploadExternal: AsyncMock;
    };
    readonly oauth: {
      readonly v2: {
        readonly access: AsyncMock;
      };
    };
    readonly views: {
      readonly publish: AsyncMock;
      readonly open: AsyncMock;
      readonly update: AsyncMock;
    };
    readonly users: {
      readonly info: AsyncMock;
      readonly identities: Map<string, SlackFixtureIdentity>;
    };
  };
  readonly stripe: {
    readonly events: {
      readonly list: AsyncMock;
    };
    readonly promotionCodes: { readonly list: AsyncMock };
    readonly paymentMethods: {
      readonly list: AsyncMock;
      readonly retrieve: AsyncMock;
    };
    readonly invoices: {
      readonly list: AsyncMock;
      readonly listLineItems: AsyncMock;
      readonly retrieve: AsyncMock;
      readonly create: AsyncMock;
      readonly createPreview: AsyncMock;
      readonly del: AsyncMock;
      readonly finalizeInvoice: AsyncMock;
      readonly pay: AsyncMock;
      readonly voidInvoice: AsyncMock;
    };
    readonly invoiceItems: {
      readonly create: AsyncMock;
    };
    readonly refunds: {
      readonly list: AsyncMock;
      readonly create: AsyncMock;
      readonly retrieve: AsyncMock;
    };
    readonly creditNotes: {
      readonly list: AsyncMock;
      readonly preview: AsyncMock;
      readonly create: AsyncMock;
    };
    readonly customers: {
      readonly search: AsyncMock;
      readonly retrieve: AsyncMock;
      readonly create: AsyncMock;
      readonly update: AsyncMock;
    };
    readonly subscriptions: {
      readonly create: AsyncMock;
      readonly list: AsyncMock;
      readonly retrieve: AsyncMock;
      readonly update: AsyncMock;
      readonly cancel: AsyncMock;
    };
    readonly subscriptionSchedules: {
      readonly retrieve: AsyncMock;
      readonly create: AsyncMock;
      readonly update: AsyncMock;
      readonly release: AsyncMock;
    };
    readonly webhooks: {
      readonly constructEventAsync: UnknownMock;
    };
    readonly checkout: {
      readonly sessions: {
        readonly create: AsyncMock;
        readonly retrieve: AsyncMock;
        readonly expire: AsyncMock;
        readonly list: AsyncMock;
        readonly update: AsyncMock;
      };
    };
    readonly billingPortal: {
      readonly configurations: {
        readonly list: AsyncMock;
        readonly create: AsyncMock;
        readonly update: AsyncMock;
      };
      readonly sessions: {
        readonly create: AsyncMock;
      };
    };
    readonly prices: {
      readonly retrieve: AsyncMock;
      readonly create: AsyncMock;
    };
    readonly products: {
      readonly retrieve: AsyncMock;
    };
  };
  readonly apns: {
    readonly connect: Mock<typeof import("node:http2").connect>;
  };
  readonly webpush: {
    readonly sendNotification: AsyncMock;
  };
  readonly telegram: {
    readonly getFile: AsyncMock;
    readonly getUserProfilePhotos: AsyncMock;
  };
  readonly otel: {
    readonly registerOTel: Mock<typeof import("@vercel/otel").registerOTel>;
  };
  readonly sentry: {
    readonly captureException: SyncMock;
    readonly httpIntegration: Mock<
      typeof import("@sentry/node").httpIntegration
    >;
    readonly init: Mock<typeof import("@sentry/node").init>;
    readonly nativeNodeFetchIntegration: Mock<
      typeof import("@sentry/node").nativeNodeFetchIntegration
    >;
  };
}

interface ResendClientMock {
  readonly emails: {
    readonly send: ApiTestMocks["resend"]["send"];
  };
}
type SlackWebClientMock = Omit<
  ApiTestMocks["slack"],
  "createClient" | "useRealClient"
>;
type AxiomLoggerMock = Omit<ApiTestMocks["axiomLogging"], "useRealTransport">;
type AxiomJSTransportMock = Readonly<Record<string, never>>;

const apiTestMocks: ApiTestMocks = vi.hoisted((): ApiTestMocks => {
  const axiom = {
    useRealTelemetry: vi.fn<AxiomTelemetryMode>(),
    clientError: vi.fn<(error: Error) => void>(),
    clients: [],
    flush: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    ingest: vi.fn<(...args: unknown[]) => boolean>(),
    sdkIngest: vi.fn<(...args: unknown[]) => unknown>(),
  };

  const consoleWarn = vi.fn<(...args: unknown[]) => void>();
  const consoleError = vi.fn<(...args: unknown[]) => void>();
  const consoleLog = vi.fn<(...args: unknown[]) => void>();
  const consoleOutput = {
    capture: (): (() => void) => {
      const log = vi.spyOn(console, "log").mockImplementation(consoleLog);
      const warn = vi.spyOn(console, "warn").mockImplementation(consoleWarn);
      const error = vi.spyOn(console, "error").mockImplementation(consoleError);
      return () => {
        log.mockRestore();
        warn.mockRestore();
        error.mockRestore();
      };
    },
    log: consoleLog,
    error: consoleError,
    warn: consoleWarn,
  };

  const clerk = {
    directoryHttp: vi.fn<(endpoint: ClerkHttpEndpoint) => boolean>(),
    sessions: { getSession: vi.fn<(...args: unknown[]) => Promise<unknown>>() },
    authenticateRequest: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    verifyWebhook: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    organizations: {
      createOrganization: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      createOrganizationInvitation:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getOrganization: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getOrganizationInvitationList:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getOrganizationMembershipList:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      deleteOrganizationMembership:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      deleteOrganizationLogo: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      revokeOrganizationInvitation:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      deleteOrganization: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      updateOrganization: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      updateOrganizationMembership:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      updateOrganizationLogo: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    users: {
      createUser: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getUser: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getUserList: vi
        .fn<(...args: unknown[]) => Promise<unknown>>()
        .mockResolvedValue({ data: [] }),
      getOrganizationMembershipList:
        vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      updateUserMetadata: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    blocklistIdentifiers: {
      getBlocklistIdentifierList: vi
        .fn<(...args: unknown[]) => Promise<unknown>>()
        .mockResolvedValue({ data: [], totalCount: 0 }),
    },
  };

  const slack = {
    useRealClient: vi.fn<() => boolean | "members">(),
    createClient:
      vi.fn<(...args: SlackWebClientConstructorArguments) => void>(),
    apiCall: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    chat: {
      unfurl: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getPermalink: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      postMessage: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      postEphemeral: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    conversations: {
      members: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      open: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      history: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      replies: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    files: {
      info: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      getUploadURLExternal: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      completeUploadExternal: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    oauth: {
      v2: {
        access: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      },
    },
    views: {
      publish: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      open: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    users: {
      info: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      identities: new Map<string, SlackFixtureIdentity>(),
    },
  };

  const stripe = {
    events: {
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    promotionCodes: { list: vi.fn<(...args: unknown[]) => Promise<unknown>>() },
    paymentMethods: {
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    invoices: {
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      listLineItems: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      createPreview: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      del: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      finalizeInvoice: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      pay: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      voidInvoice: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    invoiceItems: {
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    refunds: {
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    creditNotes: {
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      preview: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    customers: {
      search: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    subscriptions: {
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      cancel: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    subscriptionSchedules: {
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      release: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    webhooks: {
      constructEventAsync: vi.fn<(...args: unknown[]) => unknown>(),
    },
    checkout: {
      sessions: {
        create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        expire: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      },
    },
    billingPortal: {
      configurations: {
        list: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
        update: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      },
      sessions: {
        create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      },
    },
    prices: {
      retrieve: vi.fn<(...args: unknown[]) => Promise<unknown>>(
        resolveDefaultStripePrice,
      ),
      create: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    products: {
      retrieve: vi
        .fn<(...args: unknown[]) => Promise<unknown>>()
        .mockImplementation((id) => {
          return Promise.resolve(apiTestStripeProduct(id));
        }),
    },
  };

  const telegram = {
    getFile: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    getUserProfilePhotos: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  };

  const axiomLogging = {
    useRealTransport: vi.fn<() => boolean>(),
    debug: vi.fn<(...args: unknown[]) => void>(),
    info: vi.fn<(...args: unknown[]) => void>(),
    warn: vi.fn<(...args: unknown[]) => void>(),
    error: vi.fn<(...args: unknown[]) => void>(),
    flush: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  };

  return {
    clerkRetryJitter: (value) => {
      const spy = vi.spyOn(Math, "random").mockReturnValue(value);
      return () => {
        spy.mockRestore();
      };
    },
    abortSignal: {
      timeout: vi.fn<(milliseconds: number) => AbortSignal | undefined>(),
    },
    ably: {
      channelGet: vi.fn<(channelName: string) => void>(),
      batchPublish: vi.fn<AblyBatchPublish>(),
      useRealBatchPublish: vi.fn<() => boolean>(),
      useRealPublish: vi.fn<() => boolean>(),
      publish: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      presenceGet: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      createTokenRequest: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    axiom,
    axiomLogging,
    console: consoleOutput,
    httpResponse: {
      observeText: (observe) => {
        const original = Response.prototype.text;
        const spy = vi
          .spyOn(Response.prototype, "text")
          .mockImplementation(async function (this: Response) {
            const text = await original.call(this);
            observe(text);
            return text;
          });
        return () => {
          spy.mockRestore();
        };
      },
    },
    browserUseCdp: {
      connect: vi.fn<(url: string) => void>(),
      command: vi.fn<(command: BrowserUseCdpCommand) => unknown>(),
    },
    dns: {
      resolve4: vi.fn<(hostname: string) => Promise<string[]>>(),
      resolve6: vi.fn<(hostname: string) => Promise<string[]>>(),
    },
    clerk,
    s3: {
      send: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      useRealGetObject: vi.fn<() => boolean>(),
      useRealHeadAndDelete: vi.fn<() => boolean>(),
      useRealListObjects: vi.fn<() => boolean>(),
      useRealUploads: vi.fn<() => boolean>(),
      getSignedUrl: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
      clientConfig: vi.fn<(...args: unknown[]) => void>(),
      requestConfig: vi.fn<(...args: unknown[]) => void>(),
    },
    resend: {
      useRealClient: vi.fn<() => boolean>(),
      send: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    signalTimers: {
      delay:
        vi.fn<
          (ms: number, options?: SignalTimerDelayOptions) => Promise<void>
        >(),
    },
    slack,
    stripe,
    apns: { connect: vi.fn<typeof import("node:http2").connect>() },
    webpush: {
      sendNotification: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    },
    telegram,
    otel: {
      registerOTel: vi.fn<typeof import("@vercel/otel").registerOTel>(),
    },
    sentry: {
      captureException: vi.fn<(...args: unknown[]) => void>(),
      httpIntegration: vi.fn<typeof import("@sentry/node").httpIntegration>(
        (options) => {
          return { name: "Http", options };
        },
      ),
      init: vi.fn<typeof import("@sentry/node").init>(),
      nativeNodeFetchIntegration: vi.fn<
        typeof import("@sentry/node").nativeNodeFetchIntegration
      >((options) => {
        return { name: "NodeFetch", options };
      }),
    },
  };
});

const originalAbortSignalTimeout = AbortSignal.timeout.bind(AbortSignal);
vi.spyOn(AbortSignal, "timeout").mockImplementation((milliseconds) => {
  return (
    apiTestMocks.abortSignal.timeout(milliseconds) ??
    originalAbortSignalTimeout(milliseconds)
  );
});

const browserUseCdpCommandSchema = object({
  id: number().int(),
  method: string(),
  params: record(string(), zUnknown()),
  sessionId: string().optional(),
});

function defaultBrowserUseCdpResult(command: BrowserUseCdpCommand): unknown {
  const bootstrap = browserExtensionBootstrap(command);
  if (bootstrap !== undefined) {
    return bootstrap;
  }
  const native = browserExtensionRequest(command);
  if (native) {
    const window = {
      id: 7,
      focused: true,
      tabs: [
        {
          id: 1,
          windowId: 7,
          index: 0,
          active: true,
          pinned: false,
          discarded: false,
          url: "about:blank",
        },
      ],
    };
    if (native.method === "hello") {
      return browserExtensionReply({
        protocol: 1,
        capabilities: ["windows", "tabs", "events", "identity-probe"],
      });
    }
    if (native.method === "listWindows") {
      return browserExtensionReply([window]);
    }
    if (native.method === "getWindow") {
      return browserExtensionReply(native.windowId === 7 ? window : null);
    }
    if (native.method === "closeWindow") {
      return browserExtensionReply(null);
    }
    throw new Error(`Unhandled native browser request: ${native.method}`);
  }
  if (command.method === "Target.getTargets") {
    return {
      targetInfos: [
        { targetId: "page-target", type: "page", url: "about:blank" },
      ],
    };
  }
  if (command.method === "Target.createTarget") {
    return { targetId: "page-target" };
  }
  if (command.method === "Browser.getWindowForTarget") {
    return { windowId: 7 };
  }
  if (command.method === "Browser.getWindowBounds") {
    return {
      bounds: {
        left: 0,
        top: 0,
        width: 800,
        height: 600,
        windowState: "normal",
      },
    };
  }
  return {};
}

export function browserUseCdpHandler(
  url: string,
  eventsBeforeReply?: (
    command: BrowserUseCdpCommand,
  ) => readonly Readonly<Record<string, unknown>>[],
  withholdReply?: (command: BrowserUseCdpCommand) => boolean,
  afterReply?: (command: BrowserUseCdpCommand) => void,
) {
  const cdp = ws.link(url);
  return cdp.addEventListener("connection", ({ client }) => {
    apiTestMocks.browserUseCdp.connect(url);
    client.addEventListener("message", (event) => {
      if (typeof event.data !== "string") {
        throw new Error("Expected a text CDP command");
      }
      const command = browserUseCdpCommandSchema.parse(JSON.parse(event.data));
      const mockedResult = apiTestMocks.browserUseCdp.command(command);
      let result =
        browserExtensionRequest(command) ||
        browserExtensionBootstrap(command) !== undefined
          ? defaultBrowserUseCdpResult(command)
          : (mockedResult ?? defaultBrowserUseCdpResult(command));
      if (
        command.method === "Target.getTargets" &&
        !(result instanceof Error)
      ) {
        const inventory = object({ targetInfos: array(zUnknown()) }).parse(
          result,
        );
        result = {
          targetInfos: [...inventory.targetInfos, ...TEST_EXTENSION_TARGETS],
        };
      }
      for (const beforeReply of [
        ...browserExtensionBootstrapEvents(command),
        ...(eventsBeforeReply?.(command) ?? []),
      ]) {
        client.send(JSON.stringify(beforeReply));
      }
      if (withholdReply?.(command)) {
        return;
      }
      if (result instanceof Error) {
        client.send(
          JSON.stringify({
            id: command.id,
            error: { message: result.message },
          }),
        );
        afterReply?.(command);
        return;
      }
      client.send(
        JSON.stringify({
          id: command.id,
          result,
        }),
      );
      afterReply?.(command);
    });
  });
}

vi.mock("@aws-sdk/client-s3", (importOriginal) => {
  type ActualS3Module = typeof import("@aws-sdk/client-s3");
  let actualS3Promise: Promise<ActualS3Module> | undefined;
  async function loadActualS3(): Promise<ActualS3Module> {
    const pending = (actualS3Promise ??= importOriginal<ActualS3Module>());
    const settled = await settleIncludingAbort(pending);
    if (!settled.ok) {
      if (actualS3Promise === pending) {
        actualS3Promise = undefined;
      }
      throw settled.error;
    }
    return settled.value;
  }
  type RequestOptions = { readonly abortSignal?: AbortSignal };
  class AbortMultipartUploadCommand {
    readonly input: unknown;

    constructor(input: unknown) {
      this.input = input;
    }
  }

  class CompleteMultipartUploadCommand {
    readonly input: CompleteMultipartUploadCommandInput;

    constructor(input: CompleteMultipartUploadCommandInput) {
      this.input = input;
    }
  }

  class CopyObjectCommand {
    readonly input: unknown;

    constructor(input: unknown) {
      this.input = input;
    }
  }

  class CreateMultipartUploadCommand {
    readonly input: CreateMultipartUploadCommandInput;

    constructor(input: CreateMultipartUploadCommandInput) {
      this.input = input;
    }
  }

  class GetObjectCommand {
    readonly input: GetObjectCommandInput;

    constructor(input: GetObjectCommandInput) {
      this.input = input;
    }
  }

  class HeadObjectCommand {
    readonly input: HeadObjectCommandInput;

    constructor(input: HeadObjectCommandInput) {
      this.input = input;
    }
  }

  class ListObjectsV2Command {
    readonly input: ListObjectsV2CommandInput;

    constructor(input: ListObjectsV2CommandInput) {
      this.input = input;
    }
  }

  class ListPartsCommand {
    readonly input: unknown;

    constructor(input: unknown) {
      this.input = input;
    }
  }

  class ListMultipartUploadsCommand {
    readonly input: unknown;

    constructor(input: unknown) {
      this.input = input;
    }
  }

  class DeleteObjectsCommand {
    readonly input: DeleteObjectsCommandInput;

    constructor(input: DeleteObjectsCommandInput) {
      this.input = input;
    }
  }

  class PutObjectCommand {
    readonly input: PutObjectCommandInput;

    constructor(input: PutObjectCommandInput) {
      this.input = input;
    }
  }

  class S3Client {
    readonly config: unknown;
    readonly #sdkConfig: S3ClientConfig;
    #httpClient: RealS3Client | undefined;
    readonly destroy = vi.fn<() => void>(() => {
      this.#httpClient?.destroy();
    });

    constructor(config: S3ClientConfig) {
      this.#sdkConfig = config;
      this.config = {
        ...config,
        requestHandler: config.requestHandler ?? {
          handle: (...args: unknown[]) => {
            return apiTestMocks.s3.send(...args);
          },
        },
      };
      apiTestMocks.s3.clientConfig(config);
    }

    send(
      ...args: [command: unknown, options?: RequestOptions]
    ): Promise<unknown> {
      apiTestMocks.s3.requestConfig(this.config);
      const [command, options] = args;
      if (
        command instanceof GetObjectCommand &&
        apiTestMocks.s3.useRealGetObject()
      ) {
        return this.#sendStorageHttp(command, options);
      }
      if (
        (command instanceof HeadObjectCommand ||
          command instanceof DeleteObjectsCommand) &&
        apiTestMocks.s3.useRealHeadAndDelete()
      ) {
        return this.#sendStorageHttp(command, options);
      }
      if (
        command instanceof ListObjectsV2Command &&
        apiTestMocks.s3.useRealListObjects()
      ) {
        return this.#sendStorageHttp(command, options);
      }
      if (
        (command instanceof PutObjectCommand ||
          command instanceof CreateMultipartUploadCommand ||
          command instanceof UploadPartCommand ||
          command instanceof CompleteMultipartUploadCommand) &&
        apiTestMocks.s3.useRealUploads()
      ) {
        return this.#sendStorageHttp(command, options);
      }
      return apiTestMocks.s3.send(...args);
    }

    async #sendStorageHttp(
      command:
        | GetObjectCommand
        | HeadObjectCommand
        | DeleteObjectsCommand
        | ListObjectsV2Command
        | PutObjectCommand
        | CreateMultipartUploadCommand
        | UploadPartCommand
        | CompleteMultipartUploadCommand,
      options?: RequestOptions,
    ) {
      const actual = await loadActualS3();
      this.#httpClient ??= new actual.S3Client(this.#sdkConfig);
      if (command instanceof GetObjectCommand) {
        return await this.#httpClient.send(
          new actual.GetObjectCommand(command.input),
          options,
        );
      }
      if (command instanceof HeadObjectCommand) {
        return await this.#httpClient.send(
          new actual.HeadObjectCommand(command.input),
          options,
        );
      }
      if (command instanceof ListObjectsV2Command) {
        return await this.#httpClient.send(
          new actual.ListObjectsV2Command(command.input),
          options,
        );
      }
      if (command instanceof PutObjectCommand) {
        return await this.#httpClient.send(
          new actual.PutObjectCommand(command.input),
          options,
        );
      }
      if (command instanceof CreateMultipartUploadCommand) {
        return await this.#httpClient.send(
          new actual.CreateMultipartUploadCommand(command.input),
          options,
        );
      }
      if (command instanceof UploadPartCommand) {
        return await this.#httpClient.send(
          new actual.UploadPartCommand(command.input),
          options,
        );
      }
      if (command instanceof CompleteMultipartUploadCommand) {
        return await this.#httpClient.send(
          new actual.CompleteMultipartUploadCommand(command.input),
          options,
        );
      }
      return await this.#httpClient.send(
        new actual.DeleteObjectsCommand(command.input),
        options,
      );
    }
  }

  class UploadPartCommand {
    readonly input: UploadPartCommandInput;

    constructor(input: UploadPartCommandInput) {
      this.input = input;
    }
  }

  return {
    AbortMultipartUploadCommand,
    CompleteMultipartUploadCommand,
    CopyObjectCommand,
    CreateMultipartUploadCommand,
    DeleteObjectsCommand,
    GetObjectCommand,
    HeadObjectCommand,
    ListObjectsV2Command,
    ListPartsCommand,
    ListMultipartUploadsCommand,
    PutObjectCommand,
    S3Client,
    UploadPartCommand,
  };
});

vi.mock("@aws-sdk/s3-request-presigner", () => {
  return {
    getSignedUrl: (...args: unknown[]): Promise<unknown> => {
      return apiTestMocks.s3.getSignedUrl(...args);
    },
  };
});

function isBoundedRequest(
  args: readonly unknown[],
): args is readonly [URL, RequestOptionsLike, BoundedRequestCallback] {
  const [url, options, callback] = args;
  return (
    url instanceof URL &&
    typeof options === "object" &&
    options !== null &&
    (options as RequestOptionsLike).agent === false &&
    typeof callback === "function"
  );
}

async function mockBoundedRequestModule<TModule extends object>(
  importOriginal: () => Promise<TModule>,
) {
  const actual = await importOriginal();
  const actualRequest = (actual as { request: (...args: unknown[]) => unknown })
    .request;
  const { EventEmitter } = await import("node:events");
  const { Readable } = await import("node:stream");
  const { createBrotliCompress, createDeflate, createGzip } =
    await import("node:zlib");
  const request = (...args: unknown[]) => {
    if (!isBoundedRequest(args)) {
      return actualRequest(...args);
    }
    const [url, options, callback] = args;
    const req = new EventEmitter() as InstanceType<typeof EventEmitter> & {
      end: (body?: string | Uint8Array) => void;
    };
    req.end = (requestBody?: string | Uint8Array) => {
      queueMicrotask(() => {
        void (async () => {
          const fetched = await fetch(url, {
            method: options.method,
            headers: options.headers,
            body:
              options.method === "GET" || options.method === "HEAD"
                ? undefined
                : requestBody,
            redirect: "manual",
            signal: options.signal,
          });
          const headers: Record<string, string> = {};
          for (const [key, value] of fetched.headers) {
            headers[key] = value;
          }
          const rawBody = fetched.body
            ? Readable.from(fetched.body, { objectMode: false })
            : Readable.from([]);
          // MSW's FetchInterceptor transparently decompresses responses while
          // keeping Content-Encoding, whereas real node:https yields wire bytes.
          const contentEncoding = (headers["content-encoding"] ?? "")
            .trim()
            .toLowerCase();
          const encoder = !fetched.body
            ? null
            : contentEncoding === "gzip" || contentEncoding === "x-gzip"
              ? createGzip()
              : contentEncoding === "deflate"
                ? createDeflate()
                : contentEncoding === "br"
                  ? createBrotliCompress()
                  : null;
          let body: NodeJS.ReadableStream = rawBody;
          if (encoder) {
            rawBody.on("error", (error) => {
              if (!encoder.destroyed) {
                encoder.destroy(error);
              }
            });
            encoder.on("close", () => {
              if (!rawBody.destroyed) {
                rawBody.destroy();
              }
            });
            rawBody.pipe(encoder);
            body = encoder;
          }
          callback(
            Object.assign(body, {
              headers,
              statusCode: fetched.status,
              statusMessage: fetched.statusText,
            }),
          );
        })().catch((error: unknown) => {
          req.emit("error", error);
        });
      });
    };
    return req;
  };
  return { ...actual, request };
}

vi.mock("node:https", async (importOriginal) => {
  return await mockBoundedRequestModule(
    importOriginal as () => Promise<typeof import("node:https")>,
  );
});

vi.mock("node:dns/promises", () => {
  return {
    resolve4: apiTestMocks.dns.resolve4,
    resolve6: apiTestMocks.dns.resolve6,
  };
});

vi.mock("node:http", async (importOriginal) => {
  return await mockBoundedRequestModule(
    importOriginal as () => Promise<typeof import("node:http")>,
  );
});

vi.mock("@clerk/backend", async (importOriginal) => {
  const original = await importOriginal<typeof import("@clerk/backend")>();
  return {
    verifyToken: original.verifyToken,
    createClerkClient: (
      options: Parameters<typeof original.createClerkClient>[0],
    ) => {
      const mocks = apiTestMocks.clerk;
      const sdk = original.createClerkClient(options);
      // The application binds SDK methods once. Select the transport at call time
      // so later cases and teardown see the reset registry.
      function directory<Args extends unknown[]>(
        fallback: AsyncMock,
        real: (...args: Args) => Promise<unknown>,
        endpoint: ClerkHttpEndpoint,
      ) {
        return (...args: Args) => {
          return mocks.directoryHttp(endpoint)
            ? real(...args)
            : fallback(...args);
        };
      }
      const orgs = sdk.organizations;
      const users = sdk.users;
      return {
        ...mocks,
        users: {
          ...mocks.users,
          getOrganizationMembershipList: directory(
            mocks.users.getOrganizationMembershipList,
            users.getOrganizationMembershipList.bind(users),
            "memberships",
          ),
          getUserList: directory(
            mocks.users.getUserList,
            users.getUserList.bind(users),
            "users",
          ),
        },
        organizations: {
          ...mocks.organizations,
          getOrganization: directory(
            mocks.organizations.getOrganization,
            orgs.getOrganization.bind(orgs),
            "organization",
          ),
          getOrganizationMembershipList: directory(
            mocks.organizations.getOrganizationMembershipList,
            orgs.getOrganizationMembershipList.bind(orgs),
            "memberships",
          ),
          updateOrganizationMembership: directory(
            mocks.organizations.updateOrganizationMembership,
            orgs.updateOrganizationMembership.bind(orgs),
            "roles",
          ),
          deleteOrganizationMembership: directory(
            mocks.organizations.deleteOrganizationMembership,
            orgs.deleteOrganizationMembership.bind(orgs),
            "roles",
          ),
          updateOrganization: directory(
            mocks.organizations.updateOrganization,
            orgs.updateOrganization.bind(orgs),
            "organization",
          ),
          revokeOrganizationInvitation: directory(
            mocks.organizations.revokeOrganizationInvitation,
            orgs.revokeOrganizationInvitation.bind(orgs),
            "invitations",
          ),
          createOrganizationInvitation: directory(
            mocks.organizations.createOrganizationInvitation,
            orgs.createOrganizationInvitation.bind(orgs),
            "invitations",
          ),
        },
      };
    },
  };
});

vi.mock("@clerk/backend/webhooks", () => {
  return {
    verifyWebhook: (...args: unknown[]): Promise<unknown> => {
      return apiTestMocks.clerk.verifyWebhook(...args);
    },
  };
});

vi.mock("node:http2", async (importActual) => {
  const actual = await importActual<typeof import("node:http2")>();
  return {
    ...actual,
    default: {
      ...actual,
      connect: (...args: Parameters<typeof actual.connect>) => {
        return apiTestMocks.apns.connect(...args);
      },
    },
  };
});

vi.mock("web-push", async (importActual) => {
  const actual = await importActual<typeof import("web-push")>();
  return {
    ...actual,
    default: {
      sendNotification: (...args: unknown[]): Promise<unknown> => {
        return apiTestMocks.webpush.sendNotification(...args);
      },
    },
    sendNotification: (...args: unknown[]): Promise<unknown> => {
      return apiTestMocks.webpush.sendNotification(...args);
    },
  };
});

vi.mock("resend", async (importOriginal) => {
  const actual = await importOriginal<typeof import("resend")>();
  return {
    Resend: vi.fn<
      (
        ...args: ResendConstructorArguments
      ) => ResendClientMock | InstanceType<typeof actual.Resend>
    >(function (...args) {
      if (apiTestMocks.resend.useRealClient()) {
        return new actual.Resend(...args);
      }
      const client: ResendClientMock = {
        emails: {
          send: apiTestMocks.resend.send,
        },
      };
      return client;
    }),
  };
});

vi.mock("signal-timers", async (importOriginal) => {
  const actual = await importOriginal<typeof import("signal-timers")>();
  return {
    ...actual,
    delay: (ms: number, options?: SignalTimerDelayOptions): Promise<void> => {
      if (apiTestMocks.signalTimers.delay.getMockImplementation()) {
        return apiTestMocks.signalTimers.delay(ms, options);
      }
      return actual.delay(ms, options);
    },
  };
});

vi.mock("ably", async (importOriginal) => {
  const actual = await importOriginal<typeof import("ably")>();
  class MockRest {
    private realPublishClient: InstanceType<typeof actual.Rest> | undefined;

    constructor(private readonly options: ClientOptions) {}

    readonly batchPublish: AblyBatchPublish = async (spec) => {
      const mocked = apiTestMocks.ably.batchPublish(spec);
      if (apiTestMocks.ably.useRealBatchPublish()) {
        return await new actual.Rest(this.options).batchPublish(spec);
      }
      if (mocked !== undefined) {
        return await mocked;
      }
      return {
        successCount: spec.channels.length,
        failureCount: 0,
        results: spec.channels.map((channel) => {
          return {
            channel,
            messageId: "test-batch",
            serials: spec.messages.map(() => {
              return null;
            }),
          };
        }),
      };
    };
    readonly channels = {
      get: (channelName: string) => {
        apiTestMocks.ably.channelGet(channelName);
        if (apiTestMocks.ably.useRealPublish()) {
          this.realPublishClient ??= new actual.Rest(this.options);
          return this.realPublishClient.channels.get(channelName);
        }
        return {
          publish: apiTestMocks.ably.publish,
          presence: {
            get: (params: unknown) => {
              return apiTestMocks.ably.presenceGet(channelName, params);
            },
          },
        };
      },
    };
    readonly auth = {
      createTokenRequest: (...args: unknown[]): Promise<unknown> => {
        return apiTestMocks.ably.createTokenRequest(...args);
      },
    };
  }
  return { default: { Rest: MockRest } };
});

vi.mock("@sentry/node", () => {
  return apiTestMocks.sentry;
});

vi.mock("@vercel/otel", () => {
  return apiTestMocks.otel;
});

vi.mock("stripe", async (importOriginal) => {
  // Preserve the real `Stripe.errors.*` classes so route-level `instanceof`
  // checks (and tests constructing `new Stripe.errors.StripeInvalidRequestError`)
  // continue to work; only the constructor surface is stubbed.
  const actual = await importOriginal<typeof import("stripe")>();
  const MockStripe = Object.assign(
    vi.fn(() => {
      return {
        events: {
          list: apiTestMocks.stripe.events.list,
        },
        promotionCodes: { list: apiTestMocks.stripe.promotionCodes.list },
        paymentMethods: {
          list: apiTestMocks.stripe.paymentMethods.list,
          retrieve: apiTestMocks.stripe.paymentMethods.retrieve,
        },
        invoices: {
          list: apiTestMocks.stripe.invoices.list,
          listLineItems: apiTestMocks.stripe.invoices.listLineItems,
          retrieve: apiTestMocks.stripe.invoices.retrieve,
          create: apiTestMocks.stripe.invoices.create,
          createPreview: apiTestMocks.stripe.invoices.createPreview,
          del: apiTestMocks.stripe.invoices.del,
          finalizeInvoice: apiTestMocks.stripe.invoices.finalizeInvoice,
          pay: apiTestMocks.stripe.invoices.pay,
          voidInvoice: apiTestMocks.stripe.invoices.voidInvoice,
        },
        invoiceItems: {
          create: apiTestMocks.stripe.invoiceItems.create,
        },
        refunds: {
          list: apiTestMocks.stripe.refunds.list,
          create: apiTestMocks.stripe.refunds.create,
          retrieve: apiTestMocks.stripe.refunds.retrieve,
        },
        creditNotes: {
          list: apiTestMocks.stripe.creditNotes.list,
          preview: apiTestMocks.stripe.creditNotes.preview,
          create: apiTestMocks.stripe.creditNotes.create,
        },
        customers: {
          search: apiTestMocks.stripe.customers.search,
          retrieve: apiTestMocks.stripe.customers.retrieve,
          create: apiTestMocks.stripe.customers.create,
          update: apiTestMocks.stripe.customers.update,
        },
        subscriptions: {
          create: apiTestMocks.stripe.subscriptions.create,
          list: apiTestMocks.stripe.subscriptions.list,
          retrieve: apiTestMocks.stripe.subscriptions.retrieve,
          update: apiTestMocks.stripe.subscriptions.update,
          cancel: apiTestMocks.stripe.subscriptions.cancel,
        },
        subscriptionSchedules: {
          retrieve: apiTestMocks.stripe.subscriptionSchedules.retrieve,
          create: apiTestMocks.stripe.subscriptionSchedules.create,
          update: apiTestMocks.stripe.subscriptionSchedules.update,
          release: apiTestMocks.stripe.subscriptionSchedules.release,
        },
        webhooks: {
          constructEventAsync: apiTestMocks.stripe.webhooks.constructEventAsync,
        },
        checkout: {
          sessions: {
            create: apiTestMocks.stripe.checkout.sessions.create,
            retrieve: apiTestMocks.stripe.checkout.sessions.retrieve,
            expire: apiTestMocks.stripe.checkout.sessions.expire,
            list: apiTestMocks.stripe.checkout.sessions.list,
            update: apiTestMocks.stripe.checkout.sessions.update,
          },
        },
        billingPortal: {
          configurations: {
            list: apiTestMocks.stripe.billingPortal.configurations.list,
            create: apiTestMocks.stripe.billingPortal.configurations.create,
            update: apiTestMocks.stripe.billingPortal.configurations.update,
          },
          sessions: {
            create: apiTestMocks.stripe.billingPortal.sessions.create,
          },
        },
        prices: {
          retrieve: apiTestMocks.stripe.prices.retrieve,
          create: apiTestMocks.stripe.prices.create,
        },
        products: {
          retrieve: apiTestMocks.stripe.products.retrieve,
        },
      };
    }),
    { errors: actual.default.errors },
  );
  return { default: MockStripe };
});

vi.mock("@slack/web-api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@slack/web-api")>();
  function createWebClient(...args: SlackWebClientConstructorArguments) {
    apiTestMocks.slack.createClient(...args);
    const transport = apiTestMocks.slack.useRealClient();
    if (transport === true) {
      return new actual.WebClient(...args);
    }
    const client: SlackWebClientMock = {
      apiCall: apiTestMocks.slack.apiCall,
      chat: {
        unfurl: apiTestMocks.slack.chat.unfurl,
        getPermalink: apiTestMocks.slack.chat.getPermalink,
        postMessage: apiTestMocks.slack.chat.postMessage,
        postEphemeral: apiTestMocks.slack.chat.postEphemeral,
      },
      conversations: {
        members: apiTestMocks.slack.conversations.members,
        list: apiTestMocks.slack.conversations.list,
        open: apiTestMocks.slack.conversations.open,
        history: apiTestMocks.slack.conversations.history,
        replies: apiTestMocks.slack.conversations.replies,
      },
      files: {
        info: apiTestMocks.slack.files.info,
        getUploadURLExternal: apiTestMocks.slack.files.getUploadURLExternal,
        completeUploadExternal: apiTestMocks.slack.files.completeUploadExternal,
      },
      oauth: {
        v2: {
          access: apiTestMocks.slack.oauth.v2.access,
        },
      },
      views: {
        publish: apiTestMocks.slack.views.publish,
        open: apiTestMocks.slack.views.open,
        update: apiTestMocks.slack.views.update,
      },
      users: {
        info: apiTestMocks.slack.users.info,
        identities: apiTestMocks.slack.users.identities,
      },
    };
    if (transport === "members") {
      const web = new actual.WebClient(...args);
      return {
        ...client,
        conversations: {
          ...client.conversations,
          members: web.conversations.members,
        },
      };
    }
    return client;
  }
  return { WebClient: vi.fn<typeof createWebClient>(createWebClient) };
});

vi.mock("../signals/external/telegram-client", async () => {
  const actual = await vi.importActual<
    typeof import("../signals/external/telegram-client")
  >("../signals/external/telegram-client");
  return {
    ...actual,
    getFile: apiTestMocks.telegram.getFile,
    getUserProfilePhotos: apiTestMocks.telegram.getUserProfilePhotos,
  };
});

vi.mock("../signals/external/axiom", async () => {
  const actual = await vi.importActual<
    typeof import("../signals/external/axiom")
  >("../signals/external/axiom");
  return {
    ...actual,
    getDatasetName: (name: string) => {
      return apiTestMocks.axiom.useRealTelemetry()
        ? actual.getDatasetName(name)
        : name;
    },
    ingestToAxiom: (
      dataset: string,
      events: readonly Record<string, unknown>[],
    ) => {
      return apiTestMocks.axiom.useRealTelemetry(dataset)
        ? actual.ingestToAxiom(dataset, events)
        : apiTestMocks.axiom.ingest(dataset, events);
    },
    flushAxiom: () => {
      return apiTestMocks.axiom.useRealTelemetry()
        ? actual.flushAxiom()
        : apiTestMocks.axiom.flush();
    },
  };
});

async function createAxiomSdkMock() {
  const actual =
    await vi.importActual<typeof import("@axiomhq/js")>("@axiomhq/js");
  return {
    Axiom: vi.fn<
      (
        ...args: AxiomSdkConstructorArguments
      ) => AxiomSdkClientMock | AxiomSdkClient
    >(function (options) {
      if (
        apiTestMocks.axiom.useRealTelemetry() === "http" ||
        apiTestMocks.axiomLogging.useRealTransport()
      ) {
        return new actual.Axiom(options);
      }
      apiTestMocks.axiom.clientError.mockImplementation((error: Error) => {
        options.onError?.(error);
      });
      const client: AxiomSdkClientMock = {
        options,
        flush: vi.fn<AxiomSdkClient["flush"]>(async (...args) => {
          await apiTestMocks.axiom.flush(...args);
        }),
        ingest: vi.fn<AxiomSdkClient["ingest"]>((...args) => {
          apiTestMocks.axiom.sdkIngest(...args);
        }),
      };
      apiTestMocks.axiom.clients.push(client);
      return client;
    }),
  };
}

vi.mock("@axiomhq/js", createAxiomSdkMock);

async function createAxiomLoggingMock() {
  const actual =
    await vi.importActual<typeof import("@axiomhq/logging")>(
      "@axiomhq/logging",
    );
  return {
    EVENT: actual.EVENT,
    Logger: vi.fn<
      (
        ...args: AxiomLoggerConstructorArguments
      ) => AxiomLoggerMock | InstanceType<typeof actual.Logger>
    >(function (...args) {
      if (apiTestMocks.axiomLogging.useRealTransport()) {
        return new actual.Logger(...args);
      }
      const logger: AxiomLoggerMock = {
        debug: apiTestMocks.axiomLogging.debug,
        info: apiTestMocks.axiomLogging.info,
        warn: apiTestMocks.axiomLogging.warn,
        error: apiTestMocks.axiomLogging.error,
        flush: apiTestMocks.axiomLogging.flush,
      };
      return logger;
    }),
    AxiomJSTransport: vi.fn<
      (
        ...args: AxiomJSTransportConstructorArguments
      ) => AxiomJSTransportMock | InstanceType<typeof actual.AxiomJSTransport>
    >(function (...args) {
      if (apiTestMocks.axiomLogging.useRealTransport()) {
        return new actual.AxiomJSTransport(...args);
      }
      const transport: AxiomJSTransportMock = {};
      return transport;
    }),
  };
}

vi.mock("@axiomhq/logging", createAxiomLoggingMock);

// Logging integration tests import the application logger after entering this
// scope so both SDKs and the logger's cached instances belong to that test.
export async function withRealAxiomLoggingForTest(
  runTest: () => Promise<void>,
): Promise<void> {
  vi.doUnmock("@axiomhq/logging");
  vi.doUnmock("@axiomhq/js");
  vi.resetModules();
  await Promise.resolve()
    .then(runTest)
    .finally(() => {
      vi.doMock("@axiomhq/js", createAxiomSdkMock);
      vi.doMock("@axiomhq/logging", createAxiomLoggingMock);
      vi.resetModules();
    });
}

// A telemetry write that fails is not a diagnostic: production decides whether
// the request survives it, and `external/axiom.ts` plus
// `external/sandbox-op-log.ts` own the guards that make that decision. Both
// reach Axiom through this file's `@axiomhq/js` stub, so the only faithful
// place to break a write is that SDK boundary; replacing the wrappers instead
// lets the error escape where production never sees it. Routing through the
// real wrappers is part of the failure mode, not a separate step, so this
// helper enables them. Tests name the datasets to break and assert the HTTP
// response and the effect afterwards; no event payload is handed back.
type AxiomSdkTelemetryFailure =
  // `datasets` lists exact Axiom dataset names, including the
  // `AXIOM_DATASET_SUFFIX`. Omit it to fail every ingest.
  | {
      readonly mode: "ingest";
      readonly datasets?: readonly string[];
      readonly eventTypes?: readonly string[];
      readonly operationTypes?: readonly string[];
      readonly error?: Error;
    }
  // The SDK flushes a client, not a dataset, so this mode takes no filter.
  | { readonly mode: "flush" };

export function mockAxiomSdkTelemetryFailure(
  failure: AxiomSdkTelemetryFailure,
): void {
  useAxiomTelemetrySdkStub();
  if (failure.mode === "flush") {
    apiTestMocks.axiom.flush.mockRejectedValue(
      new Error("Axiom SDK flush failed"),
    );
    return;
  }
  const { datasets, eventTypes, operationTypes, error } = failure;
  apiTestMocks.axiom.sdkIngest.mockImplementation(
    (dataset: unknown, events: unknown) => {
      const matchesDataset =
        datasets === undefined ||
        (typeof dataset === "string" && datasets.includes(dataset));
      const matchesEvent =
        (eventTypes === undefined && operationTypes === undefined) ||
        array(
          object({ type: string().optional(), op_type: string().optional() }),
        )
          .parse(events)
          .some((entry) => {
            return (
              (eventTypes === undefined ||
                (entry.type !== undefined &&
                  eventTypes.includes(entry.type))) &&
              (operationTypes === undefined ||
                (entry.op_type !== undefined &&
                  operationTypes.includes(entry.op_type)))
            );
          });
      if (matchesDataset && matchesEvent) {
        throw error ?? new Error("Axiom SDK ingest failed");
      }
      return undefined;
    },
  );
}

export function useAxiomTelemetrySdkStub(): void {
  apiTestMocks.axiom.useRealTelemetry.mockReturnValue("sdk-stub");
}

export function useAxiomTelemetryHttp(onlyDataset: string): void {
  // Scope buffered writes while keeping dataset naming and flushing real.
  apiTestMocks.axiom.useRealTelemetry.mockImplementation((dataset) => {
    return dataset === undefined || dataset === onlyDataset ? "http" : false;
  });
}

export function getApiTestMocks(): ApiTestMocks {
  return apiTestMocks;
}

export function apiTestStripeCustomerId(orgId: string): string {
  return `cus_bdd_${orgId}`;
}

export function apiTestS3PresignedUrl(command: unknown): string {
  const candidate = command as {
    readonly constructor?: { readonly name?: string };
    readonly input?: { readonly Bucket?: unknown; readonly Key?: unknown };
  };
  if (candidate.constructor?.name !== "GetObjectCommand") {
    return "https://r2.example.com/upload?sig=test";
  }
  const bucket = candidate.input?.Bucket;
  const key = candidate.input?.Key;
  if (typeof bucket !== "string" || typeof key !== "string") {
    throw new Error("Expected S3 GET presign request to identify an object");
  }
  const url = new URL("https://r2.example.com/storage/archive.tar.gz");
  url.searchParams.set("sig", "bdd");
  url.searchParams.set("object", `${bucket}/${key}`);
  return url.toString();
}

export function resetApiTestMocks(): void {
  apiTestMocks.dns.resolve4.mockReset();
  apiTestMocks.dns.resolve6.mockReset();
  apiTestMocks.abortSignal.timeout.mockReset();
  apiTestMocks.ably.channelGet.mockReset();
  apiTestMocks.ably.batchPublish.mockReset();
  apiTestMocks.ably.useRealBatchPublish.mockReset();
  apiTestMocks.ably.useRealPublish.mockReset();
  apiTestMocks.ably.useRealPublish.mockReturnValue(false);
  apiTestMocks.ably.publish.mockReset();
  apiTestMocks.ably.publish.mockResolvedValue(undefined);
  apiTestMocks.ably.presenceGet.mockReset();
  apiTestMocks.ably.presenceGet.mockResolvedValue({ items: [] });
  apiTestMocks.ably.createTokenRequest.mockReset();
  apiTestMocks.axiom.useRealTelemetry.mockReset();
  apiTestMocks.axiom.useRealTelemetry.mockReturnValue(false);
  apiTestMocks.axiom.clientError.mockReset();
  apiTestMocks.axiom.clients.splice(0);
  apiTestMocks.axiom.flush.mockReset();
  apiTestMocks.axiom.ingest.mockReset();
  apiTestMocks.axiom.ingest.mockReturnValue(true);
  apiTestMocks.axiom.sdkIngest.mockReset();
  apiTestMocks.axiomLogging.useRealTransport.mockReset();
  apiTestMocks.axiomLogging.useRealTransport.mockReturnValue(false);
  apiTestMocks.axiomLogging.debug.mockReset();
  apiTestMocks.axiomLogging.info.mockReset();
  apiTestMocks.axiomLogging.warn.mockReset();
  apiTestMocks.axiomLogging.error.mockReset();
  apiTestMocks.axiomLogging.flush.mockReset();
  apiTestMocks.console.error.mockReset();
  apiTestMocks.console.log.mockReset();
  apiTestMocks.console.warn.mockReset();
  apiTestMocks.browserUseCdp.connect.mockReset();
  apiTestMocks.browserUseCdp.command.mockReset();
  apiTestMocks.clerk.directoryHttp.mockReset();
  apiTestMocks.clerk.sessions.getSession.mockReset();
  apiTestMocks.clerk.authenticateRequest.mockReset();
  apiTestMocks.clerk.verifyWebhook.mockReset();
  apiTestMocks.clerk.organizations.createOrganizationInvitation.mockReset();
  apiTestMocks.clerk.organizations.createOrganization.mockReset();
  apiTestMocks.clerk.organizations.getOrganization.mockReset();
  apiTestMocks.clerk.organizations.getOrganizationInvitationList.mockReset();
  apiTestMocks.clerk.organizations.getOrganizationMembershipList.mockReset();
  apiTestMocks.clerk.organizations.deleteOrganizationLogo.mockReset();
  apiTestMocks.clerk.organizations.deleteOrganizationMembership.mockReset();
  apiTestMocks.clerk.organizations.revokeOrganizationInvitation.mockReset();
  apiTestMocks.clerk.organizations.deleteOrganization.mockReset();
  apiTestMocks.clerk.organizations.updateOrganization.mockReset();
  apiTestMocks.clerk.organizations.updateOrganizationMembership.mockReset();
  apiTestMocks.clerk.organizations.updateOrganizationLogo.mockReset();
  apiTestMocks.clerk.users.getUser.mockReset();
  apiTestMocks.clerk.users.createUser.mockReset();
  apiTestMocks.clerk.users.getUserList.mockReset();
  apiTestMocks.clerk.users.getUserList.mockResolvedValue({ data: [] });
  apiTestMocks.clerk.users.getOrganizationMembershipList.mockReset();
  apiTestMocks.clerk.users.updateUserMetadata.mockReset();
  apiTestMocks.clerk.blocklistIdentifiers.getBlocklistIdentifierList.mockReset();
  apiTestMocks.clerk.blocklistIdentifiers.getBlocklistIdentifierList.mockResolvedValue(
    { data: [], totalCount: 0 },
  );
  apiTestMocks.s3.send.mockReset();
  apiTestMocks.s3.useRealGetObject.mockReset().mockReturnValue(false);
  apiTestMocks.s3.useRealHeadAndDelete.mockReset().mockReturnValue(false);
  apiTestMocks.s3.useRealListObjects.mockReset().mockReturnValue(false);
  apiTestMocks.s3.useRealUploads.mockReset().mockReturnValue(false);
  apiTestMocks.s3.getSignedUrl.mockReset();
  apiTestMocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, command: unknown) => {
      return Promise.resolve(apiTestS3PresignedUrl(command));
    },
  );
  apiTestMocks.s3.clientConfig.mockReset();
  apiTestMocks.resend.useRealClient.mockReset();
  apiTestMocks.resend.send.mockReset();
  apiTestMocks.signalTimers.delay.mockReset();
  apiTestMocks.slack.useRealClient.mockReset();
  apiTestMocks.slack.useRealClient.mockReturnValue(false);
  apiTestMocks.slack.apiCall.mockReset();
  apiTestMocks.slack.chat.unfurl.mockReset();
  apiTestMocks.slack.chat.getPermalink.mockReset();
  apiTestMocks.slack.chat.postMessage.mockReset();
  apiTestMocks.slack.chat.postEphemeral.mockReset();
  apiTestMocks.slack.conversations.list.mockReset();
  apiTestMocks.slack.conversations.open.mockReset();
  apiTestMocks.slack.conversations.history.mockReset();
  apiTestMocks.slack.conversations.replies.mockReset();
  apiTestMocks.slack.files.info.mockReset();
  apiTestMocks.slack.files.getUploadURLExternal.mockReset();
  apiTestMocks.slack.files.completeUploadExternal.mockReset();
  apiTestMocks.slack.oauth.v2.access.mockReset();
  apiTestMocks.slack.views.publish.mockReset();
  apiTestMocks.slack.views.open.mockReset();
  apiTestMocks.slack.views.update.mockReset();
  apiTestMocks.slack.users.info.mockReset();
  apiTestMocks.slack.users.identities.clear();
  apiTestMocks.stripe.paymentMethods.list.mockReset();
  apiTestMocks.stripe.paymentMethods.list.mockResolvedValue({ data: [] });
  apiTestMocks.stripe.invoices.list.mockReset();
  apiTestMocks.stripe.invoices.list.mockResolvedValue({
    data: [],
    has_more: false,
  });
  apiTestMocks.stripe.promotionCodes.list.mockReset();
  apiTestMocks.stripe.events.list.mockReset();
  apiTestMocks.stripe.events.list.mockResolvedValue({
    data: [],
    has_more: false,
  });
  apiTestMocks.stripe.invoices.listLineItems.mockReset();
  apiTestMocks.stripe.invoices.listLineItems.mockResolvedValue({
    data: [],
    has_more: false,
  });
  apiTestMocks.stripe.invoices.retrieve.mockReset();
  apiTestMocks.stripe.invoices.create.mockReset();
  apiTestMocks.stripe.invoices.createPreview.mockReset();
  apiTestMocks.stripe.invoices.finalizeInvoice.mockReset();
  apiTestMocks.stripe.invoices.pay.mockReset();
  apiTestMocks.stripe.invoices.voidInvoice.mockReset();
  apiTestMocks.stripe.invoiceItems.create.mockReset();
  apiTestMocks.stripe.refunds.list.mockReset();
  apiTestMocks.stripe.refunds.create.mockReset();
  apiTestMocks.stripe.refunds.retrieve.mockReset();
  apiTestMocks.stripe.creditNotes.list.mockReset();
  apiTestMocks.stripe.creditNotes.list.mockResolvedValue({
    data: [],
    has_more: false,
  });
  apiTestMocks.stripe.creditNotes.preview.mockReset();
  apiTestMocks.stripe.creditNotes.create.mockReset();
  apiTestMocks.stripe.customers.search
    .mockReset()
    .mockResolvedValue({ data: [], has_more: false });
  apiTestMocks.stripe.customers.retrieve.mockReset();
  apiTestMocks.stripe.customers.create
    .mockReset()
    .mockImplementation((params) => {
      const { metadata } = object({
        metadata: object({ orgId: string() }),
      }).parse(params);
      return Promise.resolve({ id: apiTestStripeCustomerId(metadata.orgId) });
    });
  apiTestMocks.stripe.customers.update.mockReset();
  apiTestMocks.stripe.paymentMethods.retrieve.mockReset();
  apiTestMocks.stripe.subscriptions.create.mockReset();
  apiTestMocks.stripe.subscriptions.list.mockReset();
  apiTestMocks.stripe.subscriptions.list.mockResolvedValue({ data: [] });
  apiTestMocks.stripe.subscriptions.retrieve.mockReset();
  apiTestMocks.stripe.subscriptions.update.mockReset();
  apiTestMocks.stripe.subscriptions.cancel.mockReset();
  apiTestMocks.stripe.subscriptionSchedules.retrieve.mockReset();
  apiTestMocks.stripe.subscriptionSchedules.create.mockReset();
  apiTestMocks.stripe.subscriptionSchedules.update.mockReset();
  apiTestMocks.stripe.subscriptionSchedules.release.mockReset();
  apiTestMocks.stripe.webhooks.constructEventAsync.mockReset();
  apiTestMocks.stripe.checkout.sessions.create.mockReset();
  apiTestMocks.stripe.checkout.sessions.retrieve.mockReset();
  apiTestMocks.stripe.checkout.sessions.expire.mockReset();
  apiTestMocks.stripe.checkout.sessions.list
    .mockReset()
    .mockResolvedValue({ data: [], has_more: false });
  apiTestMocks.stripe.checkout.sessions.update.mockReset();
  apiTestMocks.stripe.billingPortal.configurations.list.mockReset();
  apiTestMocks.stripe.billingPortal.configurations.create.mockReset();
  apiTestMocks.stripe.billingPortal.configurations.update.mockReset();
  apiTestMocks.stripe.billingPortal.sessions.create.mockReset();
  apiTestMocks.stripe.prices.retrieve.mockReset();
  apiTestMocks.stripe.prices.retrieve.mockImplementation(
    resolveDefaultStripePrice,
  );
  apiTestMocks.stripe.prices.create.mockReset();
  apiTestMocks.stripe.products.retrieve.mockReset();
  apiTestMocks.stripe.products.retrieve.mockImplementation((id) => {
    return Promise.resolve(apiTestStripeProduct(id));
  });
  apiTestMocks.apns.connect.mockReset();
  apiTestMocks.webpush.sendNotification.mockReset();
  apiTestMocks.webpush.sendNotification.mockResolvedValue(undefined);
  // Re-install the Stripe client override so getStripeClient() returns
  // the centralized mock surface (the vi.mock("stripe") factory above
  // doesn't compose with `new StripeSDK()` because vi.fn isn't a real
  // constructor; we route through the testOverride instead).
  mockStripeClient(apiTestMocks.stripe as unknown as StripeSDK);
  apiTestMocks.telegram.getFile.mockReset();
  apiTestMocks.telegram.getUserProfilePhotos.mockReset();
  apiTestMocks.otel.registerOTel.mockReset();
  apiTestMocks.sentry.captureException.mockReset();
  apiTestMocks.sentry.httpIntegration.mockReset();
  apiTestMocks.sentry.init.mockReset();
  apiTestMocks.sentry.nativeNodeFetchIntegration.mockReset();
}
