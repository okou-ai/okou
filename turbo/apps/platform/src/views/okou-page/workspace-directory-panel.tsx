import { FullscreenPanel, PanelBody, Skeleton } from "@okouai/ui";
import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";

import {
  directoryFullscreen$,
  toggleDirectoryFullscreen$,
  sharedThreadPreview$,
} from "../../signals/okou-page/workspace-directory-panel.ts";

import { WorkflowDetailPanel } from "../workflows-page/workflow-detail-page.tsx";
import { workflowPanelId$ } from "../../signals/workflows-page/workflows-signals.ts";
import { useTogglePanelFullscreen } from "./use-panel-actions.ts";

import { ThreadPanelHeader } from "./workspace-panel-header.tsx";

function Unavailable({ loading }: { readonly loading: boolean }) {
  const { t } = useTranslation();
  return loading ? (
    <Skeleton className="h-24 w-full rounded-xl" />
  ) : (
    <p role="status" className="text-sm text-muted-foreground">
      {t(($) => {
        return $.appShell.sidebar.workspace.unavailable;
      })}
    </p>
  );
}

function SharedThreadDetail() {
  const { t } = useTranslation();
  const preview = useLoadable(sharedThreadPreview$);
  if (preview.state !== "hasData" || !preview.data) {
    return <Unavailable loading={preview.state === "loading"} />;
  }
  return (
    <>
      <h2 className="text-xl font-semibold">{preview.data.title}</h2>
      <a
        href={
          "/share/threads/" + encodeURIComponent(preview.data.sharedThread.id)
        }
        target="_blank"
        rel="noopener noreferrer"
        className="text-sm text-link hover:underline"
      >
        {t(($) => {
          return $.appShell.sidebar.workspace.openInNewTab;
        })}
      </a>
    </>
  );
}

export function DirectoryPanel({
  type,
  onClose,
}: {
  readonly type: "sharedThread" | "skill";
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const fullscreen = useGet(directoryFullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(toggleDirectoryFullscreen$);
  const workflowId = useGet(workflowPanelId$);
  const label = t(($) => {
    if (type === "skill") {
      return $.workflows.common.workflow;
    }
    return $.appShell.sidebar.navigation.artifacts;
  });
  return (
    <FullscreenPanel
      aria-label={label}
      fullscreen={fullscreen}
      onExitFullscreen={toggleFullscreen}
    >
      <ThreadPanelHeader
        title={label}
        fullscreen={fullscreen}
        onToggleFullscreen={toggleFullscreen}
        onClose={onClose}
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      />
      {type === "skill" ? (
        <WorkflowDetailPanel key={workflowId} />
      ) : (
        <PanelBody>
          <div className="mx-auto grid max-w-xl gap-4 px-6 py-7">
            <SharedThreadDetail />
          </div>
        </PanelBody>
      )}
    </FullscreenPanel>
  );
}
