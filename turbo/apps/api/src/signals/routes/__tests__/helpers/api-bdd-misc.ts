import { installWorkflowVolumeS3Fixture } from "./workflow-volume-s3";
import { createHash } from "node:crypto";

import type { input as zInput } from "zod";
import {
  workflowsCollectionContract,
  type WorkflowFileEntry,
} from "@okouai/api-contracts/contracts/workflows";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import {
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  userPreferencesContract,
  updateUserPreferencesRequestSchema,
} from "@okouai/api-contracts/contracts/user-preferences";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import type { ApiTestUser } from "./api-bdd";
import { createRouteMocks } from "./route-test";

import { meModelProvidersDeleteRoutes } from "../../me-model-providers-delete";
import { meModelProvidersListRoutes } from "../../me-model-providers-list";
import { meModelProvidersResetSubscriptionRoutes } from "../../me-model-providers-reset-subscription";
import { meModelProvidersUpsertRoutes } from "../../me-model-providers-upsert";
import { runModelsRoutes } from "../../run-models";
import { userPreferencesRoutes } from "../../user-preferences";
import { workflowsRoutes } from "../../workflows";

const personalModelProvidersMainTestRoutes = Object.freeze([
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
]);

const personalModelProvidersByTypeTestRoutes = Object.freeze([
  ...meModelProvidersDeleteRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
]);

interface AuthHeaders {
  readonly authorization?: string;
}

type UpdateUserPreferencesInput = zInput<
  typeof updateUserPreferencesRequestSchema
>;

function authHeaders(actor: ApiTestUser | null): AuthHeaders {
  return actor ? { authorization: "Bearer clerk-session" } : {};
}

function authenticate(
  context: TestContext,
  actor: ApiTestUser | null,
): AuthHeaders {
  if (!actor) {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    return {};
  }

  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return authHeaders(actor);
}

function commandInput(command: unknown): Record<string, unknown> {
  if (
    typeof command === "object" &&
    command !== null &&
    "input" in command &&
    typeof command.input === "object" &&
    command.input !== null
  ) {
    return command.input as Record<string, unknown>;
  }
  return {};
}

function commandName(command: unknown): string {
  return typeof command === "object" && command !== null
    ? command.constructor.name
    : "";
}

function bodyBuffer(body: unknown): Buffer {
  if (Buffer.isBuffer(body)) {
    return body;
  }
  if (typeof body === "string") {
    return Buffer.from(body, "utf8");
  }
  if (body instanceof Uint8Array) {
    return Buffer.from(body);
  }
  return Buffer.alloc(0);
}

function asyncIterableOf(buffer: Buffer): AsyncIterable<Uint8Array> {
  return {
    async *[Symbol.asyncIterator]() {
      yield buffer;
    },
  };
}

function objectEtag(body: Buffer): string {
  return `"${createHash("sha256").update(body).digest("hex")}"`;
}

function rangedBody(
  body: Buffer,
  range: unknown,
): {
  readonly body: Buffer;
  readonly contentRange?: string;
} {
  if (typeof range !== "string") {
    return { body };
  }
  const match = /^bytes=(\d+)-(\d*)$/u.exec(range);
  if (!match?.[1]) {
    throw new Error(`Unsupported S3 byte range: ${range}`);
  }
  const start = Number(match[1]);
  const end = match[2] ? Number(match[2]) : body.length - 1;
  const selected = body.subarray(start, end + 1);
  return {
    body: selected,
    contentRange: `bytes ${start}-${start + selected.length - 1}/${body.length}`,
  };
}

export function createMiscRoutesApi(context: TestContext) {
  const s3Objects = new Map<string, Buffer>();
  installWorkflowVolumeS3Fixture(context, s3Objects);
  const multipartTransport = context.mocks.s3.send.getMockImplementation();
  if (!multipartTransport) {
    throw new Error("Expected the S3 multipart fixture");
  }
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const input = commandInput(command);
    const key = typeof input.Key === "string" ? input.Key : "";
    const name = commandName(command);
    if (name === "PutObjectCommand") {
      const body = bodyBuffer(input.Body);
      s3Objects.set(key, body);
      return Promise.resolve({ ETag: objectEtag(body) });
    }
    if (name === "GetObjectCommand") {
      const stored = s3Objects.get(key);
      if (!stored) {
        return Promise.resolve({ Body: undefined });
      }
      const etag = objectEtag(stored);
      if (typeof input.IfMatch === "string" && input.IfMatch !== etag) {
        throw new Error("S3 object changed before its range read");
      }
      const selected = rangedBody(stored, input.Range);
      return Promise.resolve({
        Body: asyncIterableOf(selected.body),
        ContentLength: selected.body.length,
        ContentRange: selected.contentRange,
        ETag: etag,
      });
    }
    if (name === "HeadObjectCommand") {
      const body = s3Objects.get(key);
      return Promise.resolve(
        body ? { ContentLength: body.length, ETag: objectEtag(body) } : {},
      );
    }
    return multipartTransport(command);
  });

  return {
    async readPreferences(actor: ApiTestUser) {
      return await accept(
        setupApp({ context, routes: userPreferencesRoutes })(
          userPreferencesContract,
        ).get({
          headers: authenticate(context, actor),
        }),
        [200],
      );
    },

    async readUninitializedPreferences(actor: ApiTestUser) {
      return await accept(
        setupApp({ context, routes: userPreferencesRoutes })(
          userPreferencesContract,
        ).get({
          headers: authenticate(context, actor),
        }),
        [409],
      );
    },

    async updatePreferences<TStatus extends 200 | 400 | 401 | 500>(
      actor: ApiTestUser,
      body: UpdateUserPreferencesInput,
      statuses: readonly TStatus[],
    ) {
      return await accept(
        setupApp({ context, routes: userPreferencesRoutes })(
          userPreferencesContract,
        ).update({
          headers: authenticate(context, actor),
          body,
        }),
        statuses,
      );
    },

    async createWorkflow(
      actor: ApiTestUser,
      name: string,
      input: {
        readonly content: string;
        readonly files?: readonly WorkflowFileEntry[];
        readonly visibility?: "public" | "private";
      },
      statuses: readonly (201 | 400 | 401 | 403 | 409)[],
    ) {
      return await accept(
        setupApp({ context, routes: workflowsRoutes })(
          workflowsCollectionContract,
        ).create({
          headers: authenticate(context, actor),
          body: {
            name,
            displayName: "BDD Workflow",
            description: "Created through public workflow API",
            instruction: input.content,
            ...(input.files === undefined ? {} : { files: [...input.files] }),
            ...(input.visibility === undefined
              ? {}
              : { visibility: input.visibility }),
          },
        }),
        statuses,
      );
    },

    async listPersonalModelProviders(
      actor: ApiTestUser | null,
      statuses: readonly (200 | 401 | 404 | 500)[],
    ) {
      return await accept(
        setupApp({ context, routes: personalModelProvidersMainTestRoutes })(
          personalModelProvidersMainContract,
        ).list({
          headers: authenticate(context, actor),
        }),
        statuses,
      );
    },

    async deletePersonalModelProvider(
      actor: ApiTestUser | null,
      type: "claude-code-oauth-token" | "codex-oauth-token",
      statuses: readonly (204 | 401 | 404 | 500)[],
    ) {
      return await accept(
        setupApp({
          context,
          routes: personalModelProvidersByTypeTestRoutes,
        })(personalModelProvidersByTypeContract).delete({
          headers: authenticate(context, actor),
          params: { type },
        }),
        statuses,
      );
    },

    async listRunModels(actor: ApiTestUser) {
      const response = await accept(
        setupApp({ context, routes: runModelsRoutes })(
          runModelsMainContract,
        ).list({ headers: authenticate(context, actor) }),
        [200],
      );
      return response.body;
    },
  };
}
