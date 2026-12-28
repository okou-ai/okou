"use strict";

function secure(url) {
  if (!URL.canParse(url)) return false;
  const parsed = new URL(url);
  return parsed.protocol === "https:" && !parsed.username && !parsed.password;
}

function internal(url, origin) {
  return secure(url) && new URL(url).origin === origin;
}

function trustedFrame(event, contents, origin) {
  return (
    event.sender === contents &&
    !!event.senderFrame &&
    event.senderFrame === contents.mainFrame &&
    internal(event.senderFrame.url, origin)
  );
}

function permissionRequestHandler(contents, origin) {
  return (wc, permission, callback, details) => {
    const microphone =
      permission === "media" &&
      details.mediaTypes?.length === 1 &&
      details.mediaTypes[0] === "audio";
    callback(
      wc === contents &&
        details.isMainFrame &&
        internal(details.requestingUrl, origin) &&
        (microphone ||
          permission === "notifications" ||
          permission === "clipboard-sanitized-write"),
    );
  };
}

function acceptsIdentity(config, userId, orgId) {
  return (
    !!userId && !!orgId && config.userId === userId && config.orgId === orgId
  );
}

// Clerk can redirect through its own origin until the first verified load.
function canNavigate(url, origin, signInOrigin) {
  return (
    internal(url, origin) || (!!signInOrigin && internal(url, signInOrigin))
  );
}

function commandWAction(input, contents, origin) {
  if (
    input.type !== "keyDown" ||
    !input.meta ||
    input.shift ||
    input.control ||
    input.alt ||
    input.key.toLowerCase() !== "w"
  )
    return null;
  const url = contents.getURL();
  if (!internal(url, origin)) return null;
  if (input.isAutoRepeat) return "ignore";
  return new URL(url).pathname === "/" ? "close" : "home";
}

// Mirror ServiceOrigin.authorizePreview. The native owner only supplies a
// test credential in Okou Dev. Match the exact app/API preview pair as well.
function previewAPI(origin, url, usePreviewGateway = false) {
  const match =
    /^https:\/\/(staging|pr-[1-9][0-9]*)-app(?:\.omby\.ai|-okou-app-preview\.vm0\.workers\.dev)$/.exec(
      origin,
    );
  return (
    !!match &&
    ((usePreviewGateway === true &&
      internal(url, "https://" + match[1] + "-api.omby.ai")) ||
      internal(
        url,
        "https://okou-api-preview-" + match[1] + ".vm0.workers.dev",
      )) &&
    new URL(url).pathname.startsWith("/api/")
  );
}

function canRefresh({ hiddenSince, now, visible, safe }) {
  return (
    safe && !visible && hiddenSince !== null && now - hiddenSince >= 600_000
  );
}

function isNewVersion(html, current) {
  const version = html.match(
    /<meta\s+name=["']okou-app-version["']\s+content=["']([\d.]+)["']/i,
  )?.[1];
  return !!version && !!current && version !== current;
}

// Only panel names and opaque connection IDs can cross the native pipe.
function computerRequest(action, connectionId) {
  if (action === "desktop" || action === "terminal") {
    if (
      typeof connectionId !== "string" ||
      !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(connectionId)
    )
      return null;
    return { action, connectionId };
  }
  if (
    connectionId !== undefined ||
    ![
      "permissions",
      "chrome",
      "logs",
      "settings",
      "updates",
      "online",
      "offline",
    ].includes(action)
  )
    return null;
  return { action };
}

module.exports = {
  computerRequest,
  secure,
  internal,
  trustedFrame,
  permissionRequestHandler,
  acceptsIdentity,
  previewAPI,
  canNavigate,
  commandWAction,
  canRefresh,
  isNewVersion,
};
