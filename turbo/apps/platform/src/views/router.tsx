import type { ReactNode } from "react";
import { useGet } from "ccstate-react";
import { page$, pageLayout$ } from "../signals/react-router.ts";
import { AppLayout, Workspace } from "./okou-page/sidebar-layout.tsx";
import { StartupError } from "./startup-feedback.tsx";
import { StandaloneLayout } from "./okou-page/directed-shared.tsx";

function PageSlot() {
  const page = useGet(page$);
  return page ?? <StartupError />;
}

function LayoutHost({ children }: { children: ReactNode }) {
  const layout = useGet(pageLayout$);
  if (layout === "sidebar" || layout === "chat") {
    return (
      <AppLayout>
        <Workspace chat={layout === "chat"}>{children}</Workspace>
      </AppLayout>
    );
  }
  if (layout === "standalone") {
    return <StandaloneLayout>{children}</StandaloneLayout>;
  }
  return <>{children}</>;
}

export function Router() {
  return (
    <LayoutHost>
      <PageSlot />
    </LayoutHost>
  );
}
