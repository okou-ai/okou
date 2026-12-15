import type { BrowserClerk } from "@clerk/shared/types";

type Desktop = NonNullable<Window["okouDesktop"]>;

/** Finish the native handoff before publishing any identity to the router. */
export async function connectDesktopChat(
  clerk: BrowserClerk,
  loaded: Promise<void>,
  desktop: Desktop,
): Promise<void> {
  await loaded;
  const { ticket, userId, orgId } = await desktop.start();
  if (!clerk.session && ticket && clerk.client) {
    const result = await clerk.client.signIn.create({
      strategy: "ticket",
      ticket,
    });
    if (result.status !== "complete" || !result.createdSessionId) {
      desktop.failed();
      throw new Error("Incomplete Desktop sign-in");
    }
    await clerk.setActive({
      session: result.createdSessionId,
      organization: orgId,
      // The router is still waiting on this bootstrap.
      navigate: () => {
        return Promise.resolve();
      },
    });
  }
  const sessionId = clerk.session?.id;
  if (
    !sessionId ||
    clerk.user?.id !== userId ||
    clerk.organization?.id !== orgId ||
    clerk.session?.status !== "active" ||
    clerk.session.currentTask
  ) {
    desktop.failed();
    throw new Error("Desktop identity mismatch");
  }

  const unsubscribe = clerk.addListener(({ session, user, organization }) => {
    // Clerk temporarily clears its resources during a token refresh.
    if (
      session === undefined ||
      user === undefined ||
      organization === undefined
    ) {
      return;
    }
    if (
      session?.id !== sessionId ||
      user?.id !== userId ||
      organization?.id !== orgId
    ) {
      desktop.failed();
    }
  });
  desktop.onSignOut(async () => {
    unsubscribe();
    await clerk.signOut({ sessionId });
  });
  desktop.ready(sessionId);
}
