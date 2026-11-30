import {
  contentBundleSchema,
  type ContentBundle,
} from "@okouai/api-contracts/contracts/content-bundle";
import {
  workflowAttachmentsSchema,
  type WorkflowAttachments,
} from "@okouai/api-contracts/contracts/workflow-attachments";
import {
  contentBundleKey,
  readContentBundle,
  type ContentBundleFile,
} from "@okouai/core/content-bundle";
import { isMigratedWorkflowAttachment } from "@okouai/core/single-agent-migration";
import {
  extractInstructionFromSkillMd,
  synthesizeWorkflowSkillMd,
} from "@okouai/core/skill-document";
import { parseSkillFrontmatter } from "@okouai/core/skill-frontmatter";
import {
  verifyWorkflowAttachmentBundle,
  workflowAttachmentMetadata,
} from "@okouai/core/workflow-attachment-bundle";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { downloadS3BufferWithMaxBytes$ } from "../external/s3";
import { settleIncludingAbort } from "../utils";
import { BACKGROUND_JOB_LEASE_MS } from "./background-job.service";
import { publishContentBundle$ } from "./content-bundle.service";
import {
  claimWorkflowBundleWork$,
  completeWorkflowBundleWork$,
  discoverWorkflowBundleWork$,
  failWorkflowBundleWork$,
  readWorkflowForBundleBackfill$,
  type WorkflowBundleClaim,
} from "./legacy-workflow-bundle-backfill-state.service";
import { assertWorkflowAttachmentOwner } from "./workflow-attachment-cleanup.service";
import { prepareWorkflowAttachmentFiles$ } from "./workflow-attachments.service";

export const WORKFLOW_BUNDLE_BACKFILL_BATCH_SIZE = 3;
const TICK_BUDGET_MS = 20_000;

const readVerifiedContent$ = command(
  async ({ set }, bundle: ContentBundle, signal: AbortSignal) => {
    const bytes = await set(
      downloadS3BufferWithMaxBytes$,
      {
        bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        key: contentBundleKey(bundle.sha256),
        maxBytes: bundle.archiveBytes,
      },
      signal,
    );
    signal.throwIfAborted();
    return readContentBundle(bytes, bundle);
  },
);

function verifyWorkflowPackage(
  row: Parameters<typeof synthesizeWorkflowSkillMd>[0],
  attachments: WorkflowAttachments,
  files: readonly ContentBundleFile[],
) {
  const skill = files.find((file) => {
    return file.path === "SKILL.md";
  });
  const desired = Buffer.from(synthesizeWorkflowSkillMd(row), "utf8");
  const instruction = (row.instruction ?? "").trim();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  if (!skill) {
    const legacy = files[0];
    if (
      !row.name.endsWith("--instruction") ||
      attachments.kind !== "empty" ||
      files.length !== 1 ||
      legacy?.path !== "instructions.md" ||
      decoder.decode(legacy.content).trim() !== instruction
    ) {
      throw new Error("Unrecognized legacy Workflow document");
    }
  } else if (!skill.content.equals(desired)) {
    const actual = decoder.decode(skill.content);
    if (
      !/^---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/u.test(actual) ||
      !parseSkillFrontmatter(actual).name ||
      extractInstructionFromSkillMd(actual) !== instruction
    ) {
      throw new Error("Workflow package and instruction disagree");
    }
  }

  const filesToKeep = skill
    ? files.filter((file) => {
        return file.path !== "SKILL.md";
      })
    : [];
  const metadata = workflowAttachmentMetadata(filesToKeep);
  const expected = attachments.kind === "bundle" ? attachments.files : [];
  if (JSON.stringify(metadata) !== JSON.stringify(expected)) {
    throw new Error("Workflow attachment metadata disagrees with the package");
  }
  return {
    desired,
    filesToKeep,
    canonical: skill?.content.equals(desired) === true,
  };
}

const reownWorkflowAttachments$ = command(
  async (
    { set },
    {
      row,
      filesToKeep,
    }: {
      readonly row: {
        readonly orgId: string;
        readonly id: string;
        readonly ownerUserId: string;
      };
      readonly filesToKeep: readonly ContentBundleFile[];
    },
    signal: AbortSignal,
  ) => {
    const prepared = await set(
      prepareWorkflowAttachmentFiles$,
      {
        orgId: row.orgId,
        workflowId: row.id,
        userId: row.ownerUserId,
        cleanupGraceMs: BACKGROUND_JOB_LEASE_MS,
        files: filesToKeep.map((file) => {
          return {
            path: file.path,
            content: file.content,
            ...(file.mode === 0o755 ? { mode: 0o755 as const } : {}),
          };
        }),
      },
      signal,
    );
    if (prepared.attachments.kind === "bundle") {
      const attachmentBytes = await set(
        downloadS3BufferWithMaxBytes$,
        {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: prepared.attachments.objectKey,
          maxBytes: prepared.attachments.archiveBytes,
        },
        signal,
      );
      signal.throwIfAborted();
      const verified = verifyWorkflowAttachmentBundle(
        attachmentBytes,
        prepared.attachments,
      );
      if (
        verified.some((file, index) => {
          return (file.mode === 0o755) !== (filesToKeep[index]?.mode === 0o755);
        })
      ) {
        throw new Error("Migrated Workflow attachment mode differs");
      }
    }
    return prepared;
  },
);

const migrateWorkflowBundle$ = command(
  async ({ set }, claim: WorkflowBundleClaim, signal: AbortSignal) => {
    const row = await set(
      readWorkflowForBundleBackfill$,
      claim.workflowId,
      signal,
    );
    if (!row) {
      await set(
        completeWorkflowBundleWork$,
        { claim, completion: { status: "deleted" } },
        signal,
      );
      return;
    }
    if (row.officialDefinitionName !== null) {
      throw new Error("Official Workflow cannot be migrated");
    }
    const original = contentBundleSchema.parse(row.bundle);
    const attachments = workflowAttachmentsSchema.parse(row.attachments);
    const inherited =
      attachments.kind === "bundle" &&
      isMigratedWorkflowAttachment({
        orgId: row.orgId,
        workflowId: row.id,
        objectKey: attachments.objectKey,
      });
    if (attachments.kind === "bundle" && !inherited) {
      assertWorkflowAttachmentOwner(row.orgId, row.id, attachments.objectKey);
    }

    const files = await set(readVerifiedContent$, original, signal);
    const { desired, filesToKeep, canonical } = verifyWorkflowPackage(
      row,
      attachments,
      files,
    );
    if (canonical && !inherited) {
      await set(
        completeWorkflowBundleWork$,
        {
          claim,
          completion: {
            status: "canonical",
            revision: row.revision,
            hash: original.sha256,
          },
        },
        signal,
      );
      return;
    }

    const bundle = canonical
      ? original
      : await set(
          publishContentBundle$,
          [{ path: "SKILL.md", content: desired }, ...filesToKeep],
          signal,
        );
    if (bundle.sha256 !== original.sha256) {
      await set(readVerifiedContent$, bundle, signal);
    }
    const prepared = inherited
      ? await set(reownWorkflowAttachments$, { row, filesToKeep }, signal)
      : null;
    await set(
      completeWorkflowBundleWork$,
      {
        claim,
        completion: {
          status: "migrated",
          revision: row.revision,
          bundle,
          prepared,
        },
      },
      signal,
    );
  },
);

export const processLegacyWorkflowBundleBackfill$ = command(
  async ({ set }, signal: AbortSignal) => {
    const budget = AbortSignal.timeout(TICK_BUDGET_MS);
    const workSignal = AbortSignal.any([signal, budget]);
    let processed = 0;
    const outcome = await settleIncludingAbort(async () => {
      await set(discoverWorkflowBundleWork$, workSignal);
      while (
        processed < WORKFLOW_BUNDLE_BACKFILL_BATCH_SIZE &&
        !workSignal.aborted
      ) {
        const claim = await set(claimWorkflowBundleWork$, workSignal);
        if (!claim) {
          break;
        }
        const migrated = await settleIncludingAbort(async () => {
          await set(migrateWorkflowBundle$, claim, workSignal);
        });
        signal.throwIfAborted();
        if (!migrated.ok) {
          // A later item can inherit an exhausted tick. Keep its lease until
          // expiry so a claimant can retry with a fresh budget.
          if (budget.aborted && processed > 0) {
            break;
          }
          await set(failWorkflowBundleWork$, claim, signal);
        }
        processed++;
      }
    });
    signal.throwIfAborted();
    if (!outcome.ok && !budget.aborted) {
      throw outcome.error;
    }
    return processed;
  },
);
