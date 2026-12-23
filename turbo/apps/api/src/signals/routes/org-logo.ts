import { command, computed } from "ccstate";
import { orgLogoContract } from "@okouai/api-contracts/contracts/org-logo";

import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$ } from "../context/hono";
import { clerk$, clerkOrganizationLogoRejection } from "../external/clerk";
import { settle } from "../utils";
import type { RouteEntry } from "../route-entry";

const MAX_FILE_SIZE = 2 * 1024 * 1024;

const orgLogoNotFound = Object.freeze({
  status: 404 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Org not found",
      code: "BAD_REQUEST",
    }),
  }),
});

function orgLogoBadRequest(message: string, code = "BAD_REQUEST") {
  return {
    status: 400 as const,
    body: { error: { message, code } },
  };
}

function orgLogoForbidden(message: string) {
  return {
    status: 403 as const,
    body: { error: { message, code: "BAD_REQUEST" } },
  };
}

function isOrgLookupNotFound(error: unknown): error is Error {
  return (
    error instanceof Error &&
    (error.name === "BadRequestError" || error.name === "NotFoundError")
  );
}

function isOrgLookupForbidden(error: unknown): boolean {
  return (
    error instanceof Error &&
    (error.name === "ForbiddenError" ||
      Reflect.get(error, "statusCode") === 403 ||
      Reflect.get(error, "code") === "FORBIDDEN")
  );
}

function isAllowedLogoType(type: string): boolean {
  return (
    type === "image/png" ||
    type === "image/jpeg" ||
    type === "image/gif" ||
    type === "image/webp"
  );
}

const getOrgLogoInner$ = computed(async (get) => {
  const auth = get(authContext$);
  if (!auth.orgId) {
    return orgLogoNotFound;
  }

  const client = get(clerk$);
  const result = await settle(
    client.organizations.getOrganization({
      organizationId: auth.orgId,
    }),
  );

  if (!result.ok) {
    if (isOrgLookupNotFound(result.error)) {
      return orgLogoNotFound;
    }
    throw result.error;
  }

  return {
    status: 200 as const,
    body: {
      logoUrl: result.value.imageUrl || null,
      hasImage: result.value.hasImage,
    },
  };
});

const postOrgLogoInner$ = command(async ({ get }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const orgId = auth.orgId;
  if (!orgId) {
    return orgLogoNotFound;
  }

  if (auth.orgRole !== "admin") {
    return orgLogoForbidden("Only admins can upload the logo");
  }

  const request = get(request$);
  const formData = await settle(request.raw.formData(), signal);
  if (!formData.ok) {
    if (formData.error instanceof TypeError) {
      return orgLogoBadRequest("Invalid form data");
    }
    throw formData.error;
  }

  const file = formData.value.get("file");
  if (!file || !(file instanceof File)) {
    return orgLogoBadRequest("No file provided");
  }

  if (file.size > MAX_FILE_SIZE) {
    return orgLogoBadRequest("File too large (max 2 MB)");
  }

  if (!isAllowedLogoType(file.type)) {
    return orgLogoBadRequest(`Unsupported file type: ${file.type}`);
  }

  const client = get(clerk$);
  const result = await settle(
    client.organizations.updateOrganizationLogo(orgId, { file }),
  );
  signal.throwIfAborted();

  if (!result.ok) {
    const rejection = clerkOrganizationLogoRejection(result.error);
    if (rejection === "decode_failed") {
      return orgLogoBadRequest(
        "Could not read the image. Check if the file is damaged.",
        "WORKSPACE_LOGO_DECODE_FAILED",
      );
    }
    if (rejection === "unsupported_type") {
      return orgLogoBadRequest(
        "Unsupported image format. Use PNG, JPEG, GIF, or WebP.",
        "WORKSPACE_LOGO_UNSUPPORTED_TYPE",
      );
    }
    if (rejection === "invalid_body") {
      return orgLogoBadRequest(
        "Image upload failed. Choose another image and try again.",
        "WORKSPACE_LOGO_REJECTED",
      );
    }
    if (isOrgLookupNotFound(result.error)) {
      return orgLogoNotFound;
    }
    if (isOrgLookupForbidden(result.error)) {
      return orgLogoForbidden("Access denied");
    }
    throw result.error;
  }

  return {
    status: 200 as const,
    body: {
      logoUrl: result.value.imageUrl || null,
      hasImage: result.value.hasImage,
    },
  };
});

export const orgLogoRoutes: readonly RouteEntry[] = [
  {
    route: orgLogoContract.get,
    handler: authRoute({}, getOrgLogoInner$),
  },
  {
    route: orgLogoContract.post,
    handler: authRoute({}, postOrgLogoInner$),
  },
];
