"use strict";

function webURL(url) {
  if (typeof url !== "string" || !URL.canParse(url)) return;
  const parsed = new URL(url);
  if (parsed.username || parsed.password) return;
  if (parsed.protocol === "https:" || parsed.protocol === "http:")
    return parsed;
}

// The context menu only offers the browser for destinations outside the app.
function canOpenExternal(url, origin) {
  const target = webURL(url);
  return !!target && target.origin !== origin;
}

function secure(url) {
  return webURL(url)?.protocol === "https:";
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

// Match only the links emitted by Okou controls. Never add these schemes to
// webURL: normal navigations, redirects and popups carry no trusted click.
function appLinkTarget(url) {
  if (typeof url !== "string" || url.length > 512) return;
  if (
    /^mailto:[a-zA-Z0-9._+-]+@(?:[a-zA-Z0-9-]+\.)+[a-zA-Z]{2,63}(?:\?subject=(\d{8})&body=\1)?$/.test(
      url,
    )
  ) {
    return { name: "your email app" };
  }
  if (/^sms:\+[1-9]\d{1,14}(?:\?body=\d{8})?$/.test(url)) {
    return { name: "Messages" };
  }
  const slack =
    /^slack:\/\/open(?:\?team=(T[A-Z0-9_]+))?$/.exec(url) ??
    /^slack:\/\/channel\?team=(T[A-Z0-9_]+)&id=([CDG][A-Z0-9_]+)$/.exec(url);
  if (slack) {
    const [, team, channel] = slack;
    return {
      name: "Slack",
      web: ["https://app.slack.com/client", team, channel]
        .filter(Boolean)
        .join("/"),
    };
  }
  const discord = /^discord:\/\/-\/channels\/([1-9]\d{0,19})$/.exec(url);
  if (discord && BigInt(discord[1]) <= 0xffffffffffffffffn) {
    return {
      name: "Discord",
      web: "https://discord.com/channels/" + discord[1],
    };
  }
}

function installAppLinks(win, origin, ready, { ipcMain, shell, dialog }) {
  ipcMain.on("chat:app-link", async (event, url) => {
    const allowed = () =>
      !win.isDestroyed() &&
      ready() &&
      trustedFrame(event, win.webContents, origin);
    if (!allowed()) return;
    const target = appLinkTarget(url);
    if (!target) return;
    try {
      await shell.openExternal(url);
    } catch {
      if (!allowed()) return;
      const { response } = await dialog.showMessageBox(win, {
        message: "Could not open " + target.name + ".",
        detail: target.web
          ? "You can open the web version in your browser."
          : "Check that an app is installed and configured to open this link.",
        buttons: target.web ? ["Open in Browser", "Cancel"] : ["OK"],
        cancelId: target.web ? 1 : 0,
      });
      if (target.web && response === 0 && allowed()) {
        await shell.openExternal(target.web).catch(() => {
          if (allowed())
            void dialog.showMessageBox(win, {
              message: "Could not open your browser.",
            });
        });
      }
    }
  });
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
          permission === "fullscreen" ||
          permission === "notifications" ||
          permission === "clipboard-sanitized-write"),
    );
  };
}

function configureNavigation(
  contents,
  origin,
  { allowed, preferences, shell },
) {
  const openExternal = (url) => {
    if (webURL(url)) shell.openExternal(url).catch(() => {});
  };
  contents.on("will-navigate", (event) => {
    if (allowed(event.url)) return;
    event.preventDefault();
    if (internal(contents.getURL(), origin)) openExternal(event.url);
  });
  contents.on("will-redirect", (event) => {
    if (event.isMainFrame && !allowed(event.url)) event.preventDefault();
  });
  contents.on("will-attach-webview", (event) => event.preventDefault());
  contents.setWindowOpenHandler(({ url }) => {
    if (!internal(contents.getURL(), origin)) return { action: "deny" };
    // The Web connector flows open a synchronous placeholder before obtaining
    // the provider URL. Preserve their WindowProxy, close and postMessage APIs.
    if (url === "about:blank") {
      return {
        action: "allow",
        overrideBrowserWindowOptions: {
          width: 640,
          height: 760,
          webPreferences: {
            ...preferences,
            preload: undefined,
            additionalArguments: [],
          },
        },
      };
    }
    // A separate browsing context must never replace the chat, even on our origin.
    openExternal(url);
    return { action: "deny" };
  });
  contents.on("did-create-window", (popup) => {
    const child = popup.webContents;
    const restrict = (event) => {
      if (
        event.isMainFrame &&
        event.url !== "about:blank" &&
        !secure(event.url)
      ) {
        event.preventDefault();
      }
    };
    child.on("will-navigate", restrict);
    child.on("will-redirect", restrict);
    child.setWindowOpenHandler(() => ({ action: "deny" }));
    child.on("will-attach-webview", (event) => event.preventDefault());
  });
  contents.session.setPermissionCheckHandler(
    (wc, permission, url, details) =>
      wc === contents &&
      internal(url, origin) &&
      (["media", "notifications"].includes(permission) ||
        (permission === "fullscreen" && details.isMainFrame)),
  );
  contents.session.setPermissionRequestHandler(
    permissionRequestHandler(contents, origin),
  );
}

function acceptsIdentity(config, userId, orgId) {
  return (
    !!userId && !!orgId && config.userId === userId && config.orgId === orgId
  );
}

// Bound every navigation, including a hidden refresh or a resumed session.
function watchChatPage(contents, origin, config, reset, onFailure) {
  let state = "loading";
  let refreshTarget;
  let timeout = setTimeout(fail, 60_000);
  contents.once("destroyed", () => {
    clearTimeout(timeout);
    state = "failed";
  });
  function fail(cause = "timeout") {
    if (state === "failed") return;
    // The offline document ignores late load failures but still needs a renderer.
    if (state === "offline" && cause !== "renderer") return;
    clearTimeout(timeout);
    const auth = cause === "auth";
    const recoverable = !auth && cause !== "renderer" && refreshTarget;
    state = recoverable ? "offline" : "failed";
    reset();
    // Only the host can restart a failed navigation, and only at the URL
    // the verified page was showing before the refresh.
    function retry() {
      if (state !== "offline") return;
      state = "loading";
      void contents.loadURL(refreshTarget);
    }
    onFailure(
      auth ? "auth-failed" : "failed",
      cause,
      recoverable ? retry : undefined,
    );
  }
  contents.on("did-start-navigation", (event) => {
    if (!event.isMainFrame || event.isSameDocument) return;
    if (state === "offline" || state === "failed") return;
    if (state === "ready") {
      const url = contents.getURL();
      refreshTarget = internal(url, origin) ? url : undefined;
    }
    state = "loading";
    clearTimeout(timeout);
    timeout = setTimeout(fail, 60_000);
    reset();
  });
  contents.on("did-navigate", (_, _url, status) => {
    if (state !== "loading") return;
    if (status >= 400) return fail(`http=${status}`);
    state = "committed";
  });
  contents.on("did-fail-load", (_, code, _description, _url, mainFrame) => {
    // Chromium also aborts loads superseded by a new navigation.
    if (mainFrame && code !== -3) fail(`net=${code}`);
  });
  contents.on("render-process-gone", () => fail("renderer"));
  // Before commit, the previous document can still be the trusted main frame.
  const current = (event) =>
    (state === "committed" || state === "ready") &&
    trustedFrame(event, contents, origin);
  return {
    ready: () => state === "ready",
    verify(event, userId, orgId) {
      if (!current(event)) return false;
      if (!acceptsIdentity(config, userId, orgId)) {
        fail("auth");
        return false;
      }
      clearTimeout(timeout);
      refreshTarget = undefined;
      state = "ready";
      return true;
    },
    failed(event, reason) {
      if (current(event)) fail(reason === "load" ? "entry" : "auth");
    },
  };
}

// Clerk can redirect through its own origin until the first verified load.
function canNavigate(url, origin, signInOrigin) {
  return (
    internal(url, origin) || (!!signInOrigin && internal(url, signInOrigin))
  );
}

function commandWAction(input, contents, origin, canCloseTab) {
  if (
    input.type !== "keyDown" ||
    !input.meta ||
    input.shift ||
    input.control ||
    input.alt ||
    input.key.toLowerCase() !== "w"
  )
    return null;
  const action = chatCloseAction(contents, origin, canCloseTab);
  return action && input.isAutoRepeat ? "ignore" : action;
}

function chatCloseAction(contents, origin, canCloseTab) {
  const url = contents.getURL();
  if (!internal(url, origin)) return null;
  if (canCloseTab) return "closeTab";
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
    safe === true &&
    !visible &&
    hiddenSince !== null &&
    now - hiddenSince >= 600_000
  );
}

function isNewVersion(html, current) {
  const version = html.match(
    /<meta\s+name=["']okou-app-version["']\s+content=["']([\d.]+)["']/i,
  )?.[1];
  return !!version && !!current && version !== current;
}

// The current workspace comes from the verified handoff, never the page.
function accountRequest(action, currentOrgId, organizationId) {
  if (action === "signOut" && organizationId === undefined) {
    return { action, currentOrgId };
  }
  if (
    action !== "switchWorkspace" ||
    typeof organizationId !== "string" ||
    !/^org_[A-Za-z0-9]{1,64}$/.test(organizationId) ||
    organizationId === currentOrgId
  )
    return null;
  return { action, currentOrgId, organizationId };
}

function validId(id) {
  return (
    typeof id === "string" &&
    /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(id)
  );
}

function isApprovalActionURL(url, origin) {
  if (!internal(url, origin)) return false;
  const parsed = new URL(url);
  if (parsed.search || parsed.hash) return false;
  const match = /^\/actions\/([^/]+)$/.exec(parsed.pathname);
  return !!match && validId(match[1]);
}

function approvalPopupBounds(
  workArea,
  size = { width: 420, height: 340 },
  margin = 16,
) {
  const width = Math.min(size.width, Math.max(320, workArea.width - margin * 2));
  const height = Math.min(
    size.height,
    Math.max(220, workArea.height - margin * 2),
  );
  const x = Math.max(workArea.x, workArea.x + workArea.width - width - margin);
  const y = workArea.y + margin;
  return {
    x: Math.round(x),
    y: Math.round(y),
    width: Math.round(width),
    height: Math.round(height),
  };
}

function approvalRequest(action, value) {
  if (action === "settled" && validId(value)) {
    return { action, actionId: value.toLowerCase() };
  }
  if (action === "openThread" && validId(value)) {
    return { action, threadId: value.toLowerCase() };
  }
  return null;
}

// Configure navigation for the floating approval popup without overriding the
// shared session's permission handlers owned by the main chat window.
function configureApprovalNavigation(
  contents,
  origin,
  { allowed, preferences, shell, onChildWindow },
) {
  const openExternal = (url) => {
    if (webURL(url)) shell.openExternal(url).catch(() => {});
  };
  contents.on("will-navigate", (event) => {
    if (allowed(event.url)) return;
    event.preventDefault();
    if (internal(contents.getURL(), origin)) openExternal(event.url);
  });
  contents.on("will-redirect", (event) => {
    if (event.isMainFrame && !allowed(event.url)) event.preventDefault();
  });
  contents.on("will-attach-webview", (event) => event.preventDefault());
  contents.setWindowOpenHandler(({ url }) => {
    if (!internal(contents.getURL(), origin)) return { action: "deny" };
    if (url === "about:blank") {
      return {
        action: "allow",
        overrideBrowserWindowOptions: {
          width: 640,
          height: 760,
          webPreferences: {
            ...preferences,
            preload: undefined,
            additionalArguments: [],
          },
        },
      };
    }
    openExternal(url);
    return { action: "deny" };
  });
  contents.on("did-create-window", (popup) => {
    onChildWindow?.(popup);
    const child = popup.webContents;
    const restrict = (event) => {
      if (
        event.isMainFrame &&
        event.url !== "about:blank" &&
        !secure(event.url)
      ) {
        event.preventDefault();
      }
    };
    child.on("will-navigate", restrict);
    child.on("will-redirect", restrict);
    child.setWindowOpenHandler(() => ({ action: "deny" }));
    child.on("will-attach-webview", (event) => event.preventDefault());
  });
}

// A return can resolve only the original IPC invocation. Never broadcast a
// ticket to a new document or treat receiving the URL as proof of success.
function connectorHandoff(shell) {
  let pending;
  function settle(request, result) {
    if (!request || request !== pending) return;
    pending = undefined;
    clearTimeout(request.timer);
    request.resolve(result);
  }
  return {
    active: () => !!pending,
    open(attemptId, url) {
      if (!validId(attemptId) || !secure(url)) return "failed";
      settle(pending, null);
      return new Promise((resolve) => {
        const request = {
          attemptId,
          resolve,
          timer: setTimeout(() => settle(request, "expired"), 15 * 60_000),
        };
        pending = request;
        shell
          .openExternal(new URL(url).href)
          .catch(() => settle(request, "failed"));
      });
    },
    cancel(attemptId) {
      if (pending?.attemptId === attemptId) settle(pending, null);
    },
    reset() {
      settle(pending, null);
    },
    receive({ attemptId, ticket }) {
      if (
        !pending ||
        pending.attemptId !== attemptId ||
        typeof ticket !== "string" ||
        !/^[A-Za-z0-9_-]{43}$/.test(ticket)
      )
        return false;
      settle(pending, ticket);
      return true;
    },
  };
}

// Only applySetting() verifies a matching trusted click for these actions.
// Keep them off open() and never forward arbitrary renderer fields to Swift.
function settingRequest(request) {
  if (!request || typeof request !== "object") return null;
  const { action, profileId, profileName } = request;
  if (action === "saveChromeName") {
    if (
      !validId(profileId) ||
      typeof profileName !== "string" ||
      !profileName.trim() ||
      profileName !== profileName.trim() ||
      /[\p{Cc}\p{Cs}]/u.test(profileName) ||
      [...profileName].length > 40
    )
      return null;
    return { action, profileId, profileName };
  }
  if (profileName !== undefined) return null;
  if (action === "stopChromeProfile")
    return validId(profileId) ? { action, profileId } : null;
  if (
    profileId !== undefined ||
    !["goOnline", "stopAllChrome", "revealChrome"].includes(action)
  )
    return null;
  return { action };
}

// Only typed device and session targets can cross the native pipe.
function computerRequest(action, deviceId, sessionId) {
  if (action === "agent") {
    if (
      !validId(deviceId) ||
      typeof sessionId !== "string" ||
      !/^[a-z][a-z0-9_-]{0,31}$/.test(sessionId) ||
      /^t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$/.test(sessionId)
    )
      return null;
    return { action, deviceId, agentName: sessionId };
  }
  if (sessionId !== undefined) {
    if (action !== "terminal" || !validId(sessionId) || !validId(deviceId))
      return null;
    return { action, deviceId, sessionId };
  }
  if (action === "desktop" || action === "terminal") {
    if (!validId(deviceId)) return null;
    return { action, deviceId };
  }
  if (
    deviceId !== undefined ||
    ![
      "permissions",
      "chrome",
      "logs",
      "settings",
      "updates",
      "keepAwake",
      "allowSleep",
      "accessMenu",
      "enableAccessibility",
      "enableScreenRecording",
      "accessibilitySettings",
      "recordingSettings",
      "installChrome",
    ].includes(action)
  )
    return null;
  return { action };
}

function settingsMenuItem(click) {
  return { label: "Settings…", accelerator: "Command+,", click };
}

module.exports = {
  accountRequest,
  approvalPopupBounds,
  approvalRequest,
  connectorHandoff,
  settingsMenuItem,
  configureApprovalNavigation,
  configureNavigation,
  installAppLinks,
  computerRequest,
  settingRequest,
  canOpenExternal,
  isApprovalActionURL,
  secure,
  internal,
  trustedFrame,
  permissionRequestHandler,
  acceptsIdentity,
  watchChatPage,
  previewAPI,
  canNavigate,
  chatCloseAction,
  commandWAction,
  canRefresh,
  isNewVersion,
  validId,
};
