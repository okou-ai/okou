import { ViewLifetime } from "@okouai/ui/components/ui/view-lifetime";
import { pageSignal$ } from "../signals/page-signal.ts";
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

export function PageLifetime({ children }: { children: ReactNode }) {
  const signal = useGet(pageSignal$);
  return <ViewLifetime value={signal}>{children}</ViewLifetime>;
}
export function Router() {
  return (
    <PageLifetime>
      <LayoutHost>
        <PageSlot />
      </LayoutHost>
    </PageLifetime>
  );
}
