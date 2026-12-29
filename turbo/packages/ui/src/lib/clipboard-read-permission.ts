/** Check for an existing grant without prompting or touching the clipboard. */
export async function clipboardReadPermission(): Promise<
  PermissionState | "unsupported"
> {
  if (!navigator.permissions?.query) {
    return "unsupported";
  }
  try {
    const permission = await navigator.permissions.query({
      name: "clipboard-read" as PermissionName,
    });
    return permission.state;
  } catch (error) {
    // Safari exposes Permissions but rejects descriptors it doesn't implement.
    if (error instanceof TypeError) {
      return "unsupported";
    }
    throw error;
  }
}
