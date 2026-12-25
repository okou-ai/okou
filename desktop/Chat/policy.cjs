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

module.exports = {
  secure,
  internal,
  trustedFrame,
  acceptsIdentity,
  canNavigate,
  canRefresh,
  isNewVersion,
};
