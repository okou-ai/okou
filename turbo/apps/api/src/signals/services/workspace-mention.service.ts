import { command, computed, type Computed } from "ccstate";
import { and, eq, inArray, isNull } from "drizzle-orm";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import { workspaces } from "@okouai/db/schema/workspace";
import { db$ } from "../external/db";
import {
  userMessageReferences,
  type WorkspaceFileReference,
  type WorkspaceSkillReference,
} from "./chat-user-message.service";

export interface WorkspaceMentionInput {
  readonly orgId: string;
  readonly userId: string;
  readonly document: UserMessageDocument;
}

export interface ResolvedWorkspaceMentionTarget {
  readonly workspaceId: string;
  readonly name: string;
  readonly path: string;
  readonly connectionId: string;
  readonly deviceId: string;
  readonly computerName: string;
}

export function workspaceMentionTargetsQuery(input: WorkspaceMentionInput) {
  const refs = userMessageReferences(input.document);
  const workspaceIds = [
    ...new Set([
      ...refs.workspaceFiles.map((ref) => {
        return ref.workspaceId;
      }),
      ...refs.workspaceSkills.map((ref) => {
        return ref.workspaceId;
      }),
    ]),
  ];
  return {
    refs,
    workspaceIds,
  };
}

export function workspaceMentionPrompt(args: {
  readonly workspaceFiles: readonly WorkspaceFileReference[];
  readonly workspaceSkills: readonly WorkspaceSkillReference[];
  readonly targets: ReadonlyMap<string, ResolvedWorkspaceMentionTarget>;
}): string {
  const { workspaceFiles, workspaceSkills, targets } = args;
  if (workspaceFiles.length === 0 && workspaceSkills.length === 0) {
    return "";
  }

  const lines: string[] = [
    "[Workspace references for this input]",
    "The user explicitly referenced local workspace skill(s) and/or file(s) in this message.",
  ];

  const referencedIds = [
    ...new Set([
      ...workspaceSkills.map((item) => {
        return item.workspaceId;
      }),
      ...workspaceFiles.map((item) => {
        return item.workspaceId;
      }),
    ]),
  ];

  for (const workspaceId of referencedIds) {
    const target = targets.get(workspaceId);
    const skills = workspaceSkills.filter((item) => {
      return item.workspaceId === workspaceId;
    });
    const files = workspaceFiles.filter((item) => {
      return item.workspaceId === workspaceId;
    });
    if (!target) {
      lines.push(
        JSON.stringify({
          workspaceId,
          status: "unavailable",
          skills,
          files,
        }),
      );
      continue;
    }
    lines.push(
      JSON.stringify({
        workspaceId: target.workspaceId,
        status: "available",
        workspaceName: target.name,
        workspacePath: target.path,
        computerName: target.computerName,
        connectionId: target.connectionId,
        deviceId: target.deviceId,
        ...(skills.length > 0 ? { skills } : {}),
        ...(files.length > 0 ? { files } : {}),
      }),
    );
  }

  lines.push(
    'These files and skills live on the user\'s computer, not inside the cloud sandbox. Nothing is copied or mounted automatically. For an available workspace skill, read its `SKILL.md` or command markdown at the recorded `path` on that computer before executing it (`scope: "workspace"` paths are relative to `workspacePath` unless absolute; `scope: "personal"` paths live under the user\'s home directory). For an available file or directory, resolve `path` relative to `workspacePath`. Access them via `okou computer-use shell cmd --connection-id <connectionId>` (or `okou pipe forward` + `rsync` for bulk reads). References do not grant extra device access; if the device requires approval, request access through `okou remote request-access <deviceId>`. Unavailable references cannot be read: do not substitute another path or claim to have read them.',
  );

  return lines.join("\n");
}

function workspaceMentionTargetsSubquery(input: {
  readonly orgId: string;
  readonly userId: string;
  readonly workspaceIds: readonly string[];
}) {
  return {
    orgId: input.orgId,
    userId: input.userId,
    workspaceIds: [...input.workspaceIds],
  };
}

export const resolveWorkspaceMentionPrompt$ = command(
  async (
    { get },
    input: WorkspaceMentionInput,
    signal: AbortSignal,
  ): Promise<string> => {
    signal.throwIfAborted();
    const { refs, workspaceIds } = workspaceMentionTargetsQuery(input);
    if (workspaceIds.length === 0) {
      return "";
    }
    const queryInput = workspaceMentionTargetsSubquery({
      orgId: input.orgId,
      userId: input.userId,
      workspaceIds,
    });
    const rows = await get(db$)
      .select({
        workspaceId: workspaces.id,
        name: workspaces.name,
        path: workspaces.path,
        connectionId: computerUseHosts.id,
        deviceId: remoteDevices.id,
        computerName: remoteDevices.displayName,
      })
      .from(workspaces)
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, workspaces.connectionId),
          eq(computerUseHosts.orgId, workspaces.orgId),
          eq(computerUseHosts.userId, workspaces.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .innerJoin(
        remoteDevices,
        and(
          eq(remoteDevices.id, computerUseHosts.remoteDeviceId),
          eq(remoteDevices.orgId, computerUseHosts.orgId),
          eq(remoteDevices.userId, computerUseHosts.userId),
        ),
      )
      .where(
        and(
          eq(workspaces.orgId, queryInput.orgId),
          eq(workspaces.userId, queryInput.userId),
          inArray(workspaces.id, queryInput.workspaceIds),
        ),
      );
    signal.throwIfAborted();
    const targets = new Map(
      rows.map((row) => {
        return [row.workspaceId, row] as const;
      }),
    );
    return workspaceMentionPrompt({
      workspaceFiles: refs.workspaceFiles,
      workspaceSkills: refs.workspaceSkills,
      targets,
    });
  },
);

export function createWorkspaceMentionPrompt(
  input$: Computed<Promise<WorkspaceMentionInput | null>>,
): Computed<Promise<string>> {
  return computed(async (get) => {
    const input = await get(input$);
    if (!input) {
      return "";
    }
    const { refs, workspaceIds } = workspaceMentionTargetsQuery(input);
    if (workspaceIds.length === 0) {
      return "";
    }
    const rows = await get(db$)
      .select({
        workspaceId: workspaces.id,
        name: workspaces.name,
        path: workspaces.path,
        connectionId: computerUseHosts.id,
        deviceId: remoteDevices.id,
        computerName: remoteDevices.displayName,
      })
      .from(workspaces)
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, workspaces.connectionId),
          eq(computerUseHosts.orgId, workspaces.orgId),
          eq(computerUseHosts.userId, workspaces.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .innerJoin(
        remoteDevices,
        and(
          eq(remoteDevices.id, computerUseHosts.remoteDeviceId),
          eq(remoteDevices.orgId, computerUseHosts.orgId),
          eq(remoteDevices.userId, computerUseHosts.userId),
        ),
      )
      .where(
        and(
          eq(workspaces.orgId, input.orgId),
          eq(workspaces.userId, input.userId),
          inArray(workspaces.id, workspaceIds),
        ),
      );
    const targets = new Map(
      rows.map((row) => {
        return [row.workspaceId, row] as const;
      }),
    );
    return workspaceMentionPrompt({
      workspaceFiles: refs.workspaceFiles,
      workspaceSkills: refs.workspaceSkills,
      targets,
    });
  });
}
