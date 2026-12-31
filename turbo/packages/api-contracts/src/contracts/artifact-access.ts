import { hostedSitePublicSlugSchema } from "./host";
import {
  array,
  boolean,
  enum as zEnum,
  literal,
  record,
  number,
  object,
  string,
  union,
  url,
  uuid,
  type infer as zInfer,
} from "zod";
import { artifactShareEmailSchema } from "../validators/artifact-access";
import {
  artifactIdPathParamsSchema,
  artifactTitleSchema,
} from "../validators/artifact-catalog";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const ARTIFACT_VISIBILITY_VALUES = [
  "private",
  "organization",
  "public",
] as const;

export const artifactVisibilityValueSchema = zEnum(ARTIFACT_VISIBILITY_VALUES);
export type ArtifactVisibilityValue = zInfer<
  typeof artifactVisibilityValueSchema
>;

export const artifactShareRoleSchema = zEnum(["viewer", "editor"]);
export type ArtifactShareRole = zInfer<typeof artifactShareRoleSchema>;

export const ARTIFACT_ACCESS_KINDS = [
  "file",
  "hosted-site",
  "image",
  "avatar",
  "presentation",
  "shared-thread",
] as const;

export const artifactAccessKindSchema = zEnum(ARTIFACT_ACCESS_KINDS);
export type ArtifactAccessKind = zInfer<typeof artifactAccessKindSchema>;

export const artifactVisibilityResponseSchema = object({
  artifactId: uuid(),
  kind: artifactAccessKindSchema,
  visibility: artifactVisibilityValueSchema,
  audienceRole: artifactShareRoleSchema.optional(),
  ownerUrl: url(),
  shareUrl: url().nullable(),
  shortUrl: url().nullable(),
  deploymentVersion: number().int().nullable().optional(),
  organization: object({
    id: string(),
    name: string(),
  }),
});
export type ArtifactVisibilityResponse = zInfer<
  typeof artifactVisibilityResponseSchema
>;

export const artifactShareAccountSchema = object({
  userId: string().min(1),
  email: artifactShareEmailSchema,
  name: string().nullable(),
});
export type ArtifactShareAccount = zInfer<typeof artifactShareAccountSchema>;

export const artifactUserShareEntrySchema = object({
  userId: string().min(1),
  email: string(),
  name: string().nullable().optional(),
  role: artifactShareRoleSchema,
  hasWorkspaceEditorAccess: boolean().optional(),
});
export type ArtifactUserShareEntry = zInfer<
  typeof artifactUserShareEntrySchema
>;

export const artifactEmailInvitationSchema = object({
  invitationId: uuid(),
  email: artifactShareEmailSchema,
  role: artifactShareRoleSchema,
});
export type ArtifactEmailInvitation = zInfer<
  typeof artifactEmailInvitationSchema
>;

export const addArtifactShareBodySchema = union([
  object({
    userId: string().trim().min(1),
    role: artifactShareRoleSchema.optional(),
  }),
  object({
    email: artifactShareEmailSchema,
    role: artifactShareRoleSchema.optional(),
  }),
]);
export type AddArtifactShareBody = zInfer<typeof addArtifactShareBodySchema>;

const baseErrors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  500: apiErrorSchema,
};

const limitedErrors = {
  ...baseErrors,
  429: apiErrorSchema,
};

export const prepareArtifactEditSchema = object({
  baseRevision: uuid(),
  content: object({
    kind: literal("file"),
    size: number().int().nonnegative(),
    sha256: string().regex(/^[a-f0-9]{64}$/),
  }),
});
export type PrepareArtifactEdit = zInfer<typeof prepareArtifactEditSchema>;

const editorIdentity = {
  artifactId: uuid(),
  title: string(),
  revision: uuid(),
  viewUrl: url(),
};
const editableContentSchema = union([
  object({
    ...editorIdentity,
    kind: literal("file"),
    filename: string(),
    contentType: string(),
    size: number().nonnegative().optional(),
    downloadUrl: url().optional(),
  }),
  object({
    ...editorIdentity,
    kind: literal("site"),
    publicSlug: hostedSitePublicSlugSchema,
  }),
]);
export type EditableArtifactContent = zInfer<typeof editableContentSchema>;

/**
 * Unified visibility, recipient grants, and pending email invitations keyed by
 * `artifactId`, independent of file or hosted-site storage.
 */
export const artifactAccessContract = c.router({
  rename: {
    method: "PATCH",
    path: "/api/artifacts/:artifactId/title",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    body: object({ title: artifactTitleSchema }),
    responses: { 200: object({ title: string() }), ...baseErrors },
    summary:
      "Rename an owned catalog entry without changing its content or URL",
  },
  getEditableContent: {
    method: "GET",
    path: "/api/artifacts/:artifactId/editable-content",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    query: object({ source: literal("download").optional() }),
    responses: {
      200: editableContentSchema,
      402: apiErrorSchema,
      ...baseErrors,
    },
    summary: "Open the current content of an editable artifact",
  },
  visitEditorLink: {
    method: "POST",
    path: "/api/artifacts/:artifactId/editor-visits",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: { 200: object({}), ...baseErrors },
    summary:
      "Remember a public editable artifact in the signed-in viewer's library",
  },
  prepareContentEdit: {
    method: "POST",
    path: "/api/artifacts/:artifactId/content-edits",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    body: prepareArtifactEditSchema,
    responses: {
      200: object({
        editId: uuid(),
        uploads: array(
          object({
            path: string(),
            url: url(),
            headers: record(string(), string()),
          }),
        ),
      }),
      409: apiErrorSchema,
      402: apiErrorSchema,
      ...limitedErrors,
    },
    summary: "Stage immutable replacement bytes for one editable artifact",
  },
  commitContentEdit: {
    method: "POST",
    path: "/api/artifacts/:artifactId/content-edits/:editId/commit",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema.extend({ editId: uuid() }),
    body: c.noBody(),
    responses: {
      200: object({ revision: uuid() }),
      409: apiErrorSchema,
      402: apiErrorSchema,
      ...baseErrors,
    },
    summary:
      "Publish a staged revision if its base and the current sharing policy still allow it",
  },
  getVisibility: {
    method: "GET",
    path: "/api/artifacts/:artifactId/visibility",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    responses: {
      200: artifactVisibilityResponseSchema,
      ...baseErrors,
    },
    summary: "Read unified visibility state for an owned artifact",
  },
  updateVisibility: {
    method: "PATCH",
    path: "/api/artifacts/:artifactId/visibility",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    body: object({
      visibility: artifactVisibilityValueSchema,
      audienceRole: artifactShareRoleSchema.optional(),
      expectedVisibility: artifactVisibilityValueSchema.optional(),
    }),
    responses: {
      200: artifactVisibilityResponseSchema,
      409: apiErrorSchema,
      ...baseErrors,
    },
    summary: "Update unified visibility state for an owned artifact",
  },
  listShares: {
    method: "GET",
    path: "/api/artifacts/:artifactId/shares",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    responses: {
      200: object({
        shares: array(artifactUserShareEntrySchema),
        invitations: array(artifactEmailInvitationSchema),
      }),
      ...baseErrors,
    },
    summary:
      "List recipient grants and pending email invitations for an owned artifact",
  },
  searchShareAccounts: {
    method: "GET",
    path: "/api/artifacts/:artifactId/share-accounts",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    query: object({
      query: union([literal(""), string().trim().min(2).max(254)]),
    }),
    responses: {
      200: object({ accounts: array(artifactShareAccountSchema) }),
      ...limitedErrors,
    },
    summary: "Search workspace members eligible to receive an artifact share",
  },
  addShare: {
    method: "POST",
    path: "/api/artifacts/:artifactId/shares",
    pathParams: artifactIdPathParamsSchema,
    headers: authHeadersSchema,
    body: addArtifactShareBodySchema,
    responses: {
      200: object({ share: artifactUserShareEntrySchema }),
      202: object({ invitation: artifactEmailInvitationSchema }),
      ...limitedErrors,
    },
    summary: "Invite a verified account or email address to an owned artifact",
  },
  updateInvitationRole: {
    method: "PATCH",
    path: "/api/artifacts/:artifactId/invitations/:invitationId",
    pathParams: artifactIdPathParamsSchema.extend({ invitationId: uuid() }),
    headers: authHeadersSchema,
    body: object({ role: artifactShareRoleSchema }),
    responses: {
      200: object({ role: artifactShareRoleSchema }),
      ...baseErrors,
    },
    summary: "Change a pending invitation's role without sending another email",
  },
  removeInvitation: {
    method: "DELETE",
    path: "/api/artifacts/:artifactId/invitations/:invitationId",
    pathParams: artifactIdPathParamsSchema.extend({ invitationId: uuid() }),
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: {
      200: object({ removed: uuid() }),
      ...baseErrors,
    },
    summary: "Revoke a pending email invitation from an owned artifact",
  },
  updateShareRole: {
    method: "PATCH",
    path: "/api/artifacts/:artifactId/shares/:userId",
    pathParams: artifactIdPathParamsSchema.extend({
      userId: string().trim().min(1),
    }),
    headers: authHeadersSchema,
    body: object({ role: artifactShareRoleSchema }),
    responses: {
      200: object({ role: artifactShareRoleSchema }),
      ...baseErrors,
    },
    summary:
      "Change an existing invitee's role without sending another invitation",
  },
  removeShare: {
    method: "DELETE",
    path: "/api/artifacts/:artifactId/shares/:userId",
    pathParams: artifactIdPathParamsSchema.extend({
      userId: string().trim().min(1),
    }),
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: {
      200: object({ removed: string().min(1) }),
      ...baseErrors,
    },
    summary: "Revoke a recipient's access from an owned artifact",
  },
});

export { artifactShareEmailSchema };
