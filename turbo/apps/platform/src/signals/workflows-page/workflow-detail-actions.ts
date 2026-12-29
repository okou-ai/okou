import { command } from "ccstate";
import type { WorkflowFileEntry } from "@okouai/api-contracts/contracts/workflows";

import { detachedNavigateTo$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import {
  deleteWorkflow$,
  runWorkflowAutomationNow$,
  setSelectedWorkflowFilePath$,
  setWorkflowActionDialog$,
  clearWorkflowFileDraft$,
  updateWorkflow$,
} from "./workflows-signals.ts";

export const deleteWorkflowAndReturnToList$ = command(
  async ({ set }, workflowId: string, signal: AbortSignal) => {
    await set(deleteWorkflow$, workflowId, signal);
    set(setWorkflowActionDialog$, null);
    set(detachedNavigateTo$, ROUTES.workflows);
  },
);

export const uploadWorkflowFiles$ = command(
  async (
    { set },
    input: {
      readonly workflowId: string;
      readonly filesVersion?: string;
      readonly fileContents: readonly WorkflowFileEntry[];
      readonly files: readonly File[];
    },
    signal: AbortSignal,
  ) => {
    const uploaded = await Promise.all(
      input.files.map(async (file) => {
        const path = (file.webkitRelativePath || file.name).replace(
          /^\.\//,
          "",
        );
        return { path, content: await file.text() };
      }),
    );
    // File.text() is browser-owned and cannot receive the page signal.
    signal.throwIfAborted();
    const byPath = new Map(
      input.fileContents.map((file) => {
        return [file.path, file];
      }),
    );
    for (const file of uploaded) {
      byPath.set(file.path, file);
    }
    await set(
      updateWorkflow$,
      {
        workflowId: input.workflowId,
        body: {
          ifFilesVersion: input.filesVersion,
          files: [...byPath.values()],
        },
      },
      signal,
    );
    signal.throwIfAborted();
    for (const file of uploaded) {
      set(clearWorkflowFileDraft$, input.workflowId, file.path);
    }
    set(setSelectedWorkflowFilePath$, uploaded[0]?.path ?? null);
  },
);

export const deleteWorkflowFile$ = command(
  async (
    { set },
    input: {
      readonly workflowId: string;
      readonly filesVersion?: string;
      readonly fileContents: readonly WorkflowFileEntry[];
      readonly filePath: string;
    },
    signal: AbortSignal,
  ) => {
    await set(
      updateWorkflow$,
      {
        workflowId: input.workflowId,
        body: {
          ifFilesVersion: input.filesVersion,
          files: input.fileContents.filter((file) => {
            return file.path !== input.filePath;
          }),
        },
      },
      signal,
    );
    signal.throwIfAborted();
    set(clearWorkflowFileDraft$, input.workflowId, input.filePath);
    set(setSelectedWorkflowFilePath$, null);
  },
);

export const saveWorkflowFileDraft$ = command(
  async (
    { set },
    input: {
      readonly workflowId: string;
      readonly filesVersion?: string;
      readonly fileContents: readonly WorkflowFileEntry[];
      readonly filePath: string | null;
      readonly content: string;
    },
    signal: AbortSignal,
  ) => {
    const body = input.filePath
      ? {
          ifFilesVersion: input.filesVersion,
          files: input.fileContents.map((file) => {
            return file.path === input.filePath
              ? { path: file.path, content: input.content }
              : file;
          }),
        }
      : { instruction: input.content || null };
    await set(updateWorkflow$, { workflowId: input.workflowId, body }, signal);
    signal.throwIfAborted();
    set(clearWorkflowFileDraft$, input.workflowId, input.filePath);
  },
);

export const runWorkflowAutomationAndOpenThread$ = command(
  async (
    { set },
    automationId: string,
    recencySignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    const result = await set(
      runWorkflowAutomationNow$,
      automationId,
      recencySignal,
      signal,
    );
    signal.throwIfAborted();
    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId: result.chatThreadId },
    });
  },
);
