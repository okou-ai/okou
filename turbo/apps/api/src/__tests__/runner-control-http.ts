import {
  runnerActiveInputSchema,
  runnerBrowserInvalidateSchema,
  runnerCancelSchema,
  runnerConnectorRuntimeWakeSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { RUNNER_HEARTBEAT_GENERATION_HEADER } from "@okouai/api-contracts/contracts/runner-primitives";
import { http, HttpResponse } from "msw";
import { beforeEach } from "vitest";
import type { infer as zInfer, ZodType } from "zod";
import { env } from "../lib/env";
import { server } from "../mocks/server";
import type { ApiTestMocks } from "./mocks";

interface RegisteredRunner {
  readonly heartbeatGeneration: number;
  readonly browserInvalidationReply?: (
    body: zInfer<typeof runnerBrowserInvalidateSchema>,
  ) => Response | Promise<Response>;
}

// Install before fixtures snapshot the HTTP environment. Registrations made
// after that snapshot must still be reachable for public Run cleanup.
export function runnerControlHttp(mocks: ApiTestMocks) {
  const processes = new Map<string, RegisteredRunner>();
  function control<T>(
    action: string,
    schema: ZodType<T>,
    reply?: (
      owner: RegisteredRunner,
      batch: T,
    ) => Response | Promise<Response> | undefined,
  ) {
    return http.post(`*/control/runs/${action}`, async ({ request }) => {
      const owner = processes.get(request.url.slice(0, -action.length));
      if (!owner) {
        return new HttpResponse(null, { status: 404 });
      }
      if (
        request.headers.get("authorization") !==
        `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`
      ) {
        return new HttpResponse(null, { status: 401 });
      }
      if (
        request.headers.get(RUNNER_HEARTBEAT_GENERATION_HEADER) !==
        String(owner.heartbeatGeneration)
      ) {
        return new HttpResponse(null, { status: 409 });
      }
      const batch = schema.parse(await request.json());
      return (
        (await mocks.runnerControl(action, batch)) ??
        (await reply?.(owner, batch)) ??
        HttpResponse.json({ unresolvedRunIds: [] })
      );
    });
  }
  beforeEach(() => {
    processes.clear();
    server.use(
      control("cancel", runnerCancelSchema),
      control("active-input", runnerActiveInputSchema),
      control("connector-runtime/wake", runnerConnectorRuntimeWakeSchema),
      control(
        "browser/invalidate",
        runnerBrowserInvalidateSchema,
        (owner, batch) => {
          return owner.browserInvalidationReply?.(batch);
        },
      ),
    );
  });
  return (
    hostname: string,
    runnerId: string,
    heartbeatGeneration: number,
    browserInvalidationReply?: RegisteredRunner["browserInvalidationReply"],
  ) => {
    processes.set(`https://${hostname}/runners/${runnerId}/control/runs/`, {
      heartbeatGeneration,
      browserInvalidationReply,
    });
  };
}
