/**
 * Keep a handle for navigation and cancellation. The native noopener feature
 * returns null even on success. Start with a blank document so navigation
 * cannot make the handle cross-origin before we detach the opener.
 */
export function openIsolatedWindow(
  features?: string,
):
  | { readonly kind: "opened"; readonly window: Window }
  | { readonly kind: "blocked" }
  | { readonly kind: "isolation-denied" } {
  const popup = window.open("about:blank", "_blank", features);
  if (!popup) {
    return { kind: "blocked" };
  }
  try {
    popup.opener = null;
    if (popup.opener === null) {
      return { kind: "opened", window: popup };
    }
  } catch (error) {
    // Mobile Safari can deny access even when it returned a window handle.
    if (!(error instanceof DOMException && error.name === "SecurityError")) {
      popup.close();
      throw error;
    }
  }
  popup.close();
  return { kind: "isolation-denied" };
}

/**
 * Open inside the click, but deliver native failures to the operation waiting
 * for that click. A failed navigation must not leave a blank tab behind.
 */
export async function openIsolatedWindowAt(url: string, features?: string) {
  const opened = openIsolatedWindow(features);
  if (opened.kind !== "opened") {
    return { kind: "blocked" as const };
  }
  try {
    opened.window.location.href = url;
  } catch (error) {
    opened.window.close();
    throw error;
  }
  return opened;
}
