import { CLIENT_REQUEST_ID_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { uuid } from "zod";
import type { AppRoute } from "@okouai/api-contracts/contracts/trpc-contract";
import { command, computed, state } from "ccstate";
import type { Context } from "hono";
import { RedirectStatusCode } from "hono/utils/http-status";

export interface RequestBodyPolicy {
  readonly maxBytes: number;
  readonly tooLargeMessage: string;
}

const innerRequestBodyPolicy$ = state<RequestBodyPolicy | undefined>(undefined);
const innerHonoContext$ = state<Context>({} as Context);
const innerRoute$ = state<AppRoute | null>(null);
const innerApiStartTime$ = state<number | null>(null);

export const initHono$ = command(
  (
    { set },
    context: Context,
    route: AppRoute,
    apiStartTime: number,
    requestBodyPolicy: RequestBodyPolicy | undefined,
  ): void => {
    set(innerHonoContext$, context);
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

export const userAgent$ = header("User-Agent");
export const authorization$ = header("authorization");
export const cookie$ = header("cookie");
export const runnerRemoteDevicePolicy$ = header("X-Okou-Remote-Device-Policy");

function resHeader(name: string) {
  return computed((get) => {
    const context = get(innerHonoContext$);
    return context.res.headers.get(name);
  });
}

export const resUserAgent$ = resHeader("User-Agent");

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

export const redirect$ = command(
  ({ get }, url: string | URL, status?: RedirectStatusCode) => {
    const context = get(innerHonoContext$);
    context.redirect(url, status);
  },
);
