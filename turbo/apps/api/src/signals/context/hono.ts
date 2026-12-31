import { connectionActionId$ } from "../services/chat-action-binding";
import { CLIENT_REQUEST_ID_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { uuid } from "zod";
import type { AppRoute } from "@okouai/api-contracts/contracts/trpc-contract";
import { command, computed, state } from "ccstate";
import type { Context } from "hono";
import { inferArtifactFormat } from "../../lib/mimetype";
import type { AuthContext } from "../../types/auth";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";

export type SandboxRelayState =
  | { readonly relay_state: "unreported" | "none_connected" | "unmapped" }
  | { readonly relay_state: "connected"; readonly relay_region: string };

type SandboxRelayEvent =
  { readonly relay_wake_published: boolean } | SandboxRelayState;

declare module "hono" {
  interface ContextVariableMap {
    mcpToolAuth?: Extract<AuthContext, { tokenType: "oauth" }>;
    sandboxRelay?: { readonly run_id: string } & SandboxRelayEvent;
    artifactUpload?: {
      readonly user_id: string;
      readonly org_id: string;
      readonly run_id: string;
      readonly artifact_id: string;
      readonly artifact_format: string;
    };
  }
}

export interface RequestBodyPolicy {
  readonly maxBytes: number;
  readonly tooLargeMessage: string;
}

const innerRequestBodyPolicy$ = state<RequestBodyPolicy | undefined>(undefined);
const innerHonoContext$ = state<Context>({} as Context);
const innerRoute$ = state<AppRoute | null>(null);
const innerApiStartTime$ = state<number | null>(null);

export const setSandboxRelayLog$ = command(
  ({ get }, runId: string, event: SandboxRelayEvent) => {
    get(innerHonoContext$).set("sandboxRelay", { run_id: runId, ...event });
  },
);

export const setArtifactUploadLog$ = command(
  async (
    { get, set },
    auth: AuthContext,
    createdArtifactId: string,
    file: { readonly filename: string; readonly contentType: string },
    signal: AbortSignal,
  ) => {
    if (auth.tokenType !== "agent" || !auth.orgId) {
      return;
    }
    const context = get(innerHonoContext$);
    const features = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.ArtifactUploadFormat, features)) {
      return;
    }
    context.set("artifactUpload", {
      user_id: auth.userId,
      org_id: auth.orgId,
      run_id: auth.runId,
      artifact_id: createdArtifactId,
      artifact_format: inferArtifactFormat(file.filename, file.contentType),
    });
  },
);

export const initHono$ = command(
  (
    { set },
    context: Context,
    route: AppRoute,
    apiStartTime: number,
    requestBodyPolicy: RequestBodyPolicy | undefined,
  ): void => {
    set(innerHonoContext$, context);
    set(connectionActionId$, context.req.header("X-Okou-Chat-Action"));
    set(innerRoute$, route);
    set(innerApiStartTime$, apiStartTime);
    set(innerRequestBodyPolicy$, requestBodyPolicy);
  },
);

function header(name: string) {
  return computed((get) => {
    const context = get(innerHonoContext$);
    return context.req.header(name);
  });
}

export const clerkMcpGrant$ = computed((get) => {
  return get(innerHonoContext$).get("clerkMcpGrant");
});

export const mcpToolAuth$ = computed((get) => {
  return get(innerHonoContext$).get("mcpToolAuth");
});

export const authorization$ = header("authorization");
export const cookie$ = header("cookie");

// Request
export const requestBodyPolicy$ = computed((get) => {
  return get(innerRequestBodyPolicy$);
});

export const request$ = computed((get) => {
  const context = get(innerHonoContext$);
  return context.req;
});

export interface RequestLogContext {
  readonly route: string;
  readonly x_client_request_id?: string;
}

const requestIdSchema = uuid();
export const requestLogContext$ = computed(
  (get): RequestLogContext | undefined => {
    const route = get(innerRoute$);
    if (!route) {
      return undefined;
    }
    const id = requestIdSchema.safeParse(
      get(request$).header(CLIENT_REQUEST_ID_HEADER),
    );
    return {
      route: route.path,
      ...(id.success && { x_client_request_id: id.data }),
    };
  },
);

export const route$ = computed((get): AppRoute => {
  const route = get(innerRoute$);
  if (!route) {
    throw new Error("route accessed outside a request scope");
  }
  return route;
});

export const apiStartTime$ = computed((get): number => {
  const apiStartTime = get(innerApiStartTime$);
  if (apiStartTime === null) {
    throw new Error("api start time accessed outside a request scope");
  }
  return apiStartTime;
});

export const rawPathParams$ = computed((get) => {
  const context = get(innerHonoContext$);
  return context.req.param();
});

export const rawQuery$ = computed((get) => {
  const context = get(innerHonoContext$);
  return context.req.query();
});

// Response
export const setResHeader$ = command(
  ({ get }, name: string, value?: string, options?: { append?: boolean }) => {
    const context = get(innerHonoContext$);
    context.header(name, value, options);
  },
);
