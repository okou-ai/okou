"""Fail closed on public entries and APK installation permissions in the actual pinned SDK/app merged manifest."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET

A = "{http://schemas.android.com/apk/res/android}"
CONNECTOR_CALLBACK = "ai.okou.android.ConnectorAuthorizationCallbackActivity"
SHARE = "ai.okou.android.ShareEntryActivity"
SSO = "com.clerk.api.sso.SSOReceiverActivity"
SHARED = "com.clerk.api.sharedsession.SharedSessionSyncProvider"
PROFILE = "androidx.profileinstaller.ProfileInstallReceiver"
REVOCATION = "com.google.android.gms.auth.api.signin.RevocationBoundService"
FCM_RECEIVER = "com.google.firebase.iid.FirebaseInstanceIdReceiver"
FCM_SERVICE = "ai.okou.android.push.OkouFirebaseMessagingService"
PHONE_HOST_SERVICE = "ai.okou.android.remotedevices.PhoneHostService"
PHONE_HOST_PERMISSIONS = {
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.POST_NOTIFICATIONS",
}
QS_NEW_CHAT_TILE = "ai.okou.android.entry.OkouNewChatTileService"
QS_VOICE_TILE = "ai.okou.android.entry.OkouVoiceTileService"
QS_TILE_SERVICES = {QS_NEW_CHAT_TILE, QS_VOICE_TILE}
WIDGET_QUICK_CAPTURE = "ai.okou.android.widget.QuickCaptureWidgetProvider"
WIDGET_STATUS_CHATS = "ai.okou.android.widget.StatusChatsWidgetProvider"
WIDGET_PROVIDERS = {
    WIDGET_QUICK_CAPTURE: "@xml/widget_quick_capture_info",
    WIDGET_STATUS_CHATS: "@xml/widget_status_chats_info",
}
WIDGET_REMOTE_VIEWS_SERVICE = "ai.okou.android.widget.StatusChatsWidgetRemoteViewsService"
APK_PERMISSIONS = {
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
}
SDK_INIT_PROVIDERS = {
    "com.google.firebase.provider.FirebaseInitProvider",
    "io.sentry.android.core.SentryInitProvider",
    "io.sentry.android.core.SentryPerformanceProvider",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def audit(path, package, build_type):
    content = Path(path).read_text()
    require("<!DOCTYPE" not in content and "<!ENTITY" not in content,
            "Manifest DTD/entity declarations are not supported")
    root = ET.fromstring(content)
    require(package in {"ai.okou.android", "ai.okou.android.debug"}, "Unexpected package")
    require(root.get("package") == package, "Unexpected application package")
    require(build_type in {"debug", "release", "play"}, "Unexpected Android build type")
    permissions = {
        node.get(A + "name") for node in root if node.tag.startswith("uses-permission")
    }
    expected_installs = set() if build_type == "play" else APK_PERMISSIONS
    require(permissions & APK_PERMISSIONS == expected_installs,
            f"Unexpected APK installation permissions for {build_type}: {permissions & APK_PERMISSIONS}")
    app = root.find("application")
    require(app is not None, "Missing application")
    require(app.get(A + "allowBackup") == "false", "Credentials must not enter app backup")
    require(PHONE_HOST_PERMISSIONS <= permissions,
            f"Missing phone host permissions in {build_type}: {PHONE_HOST_PERMISSIONS - permissions}")
    phone = app.find(f"service[@{A}name='{PHONE_HOST_SERVICE}']")
    require(
        phone is not None
        and phone.get(A + "exported") == "false"
        and phone.get(A + "foregroundServiceType") == "specialUse"
        and phone.find("intent-filter") is None,
        f"Missing or invalid private phone host service in {build_type}",
    )
    expected = {
        ("activity", "ai.okou.android.MainActivity"),
        ("activity", CONNECTOR_CALLBACK),
        ("activity", SHARE),
        ("activity", SSO),
        ("receiver", PROFILE),
        ("receiver", FCM_RECEIVER),
        ("service", REVOCATION),
        ("service", QS_NEW_CHAT_TILE),
        ("service", QS_VOICE_TILE),
        ("receiver", WIDGET_QUICK_CAPTURE),
        ("receiver", WIDGET_STATUS_CHATS),
    }
    if package.endswith(".debug"):
        # Compose's debug-only test manifest; never accepted in the release APK.
        expected.add(("activity", "androidx.activity.ComponentActivity"))
    found = set()
    shared_found = False
    fcm_service_found = False
    widget_remote_service_found = False
    for component in app:
        if component.tag not in {"activity", "activity-alias", "provider", "service", "receiver"}:
            continue
        name = component.get(A + "name")
        require(name not in SDK_INIT_PROVIDERS, f"{name} must be removed from the merged manifest")
        if name == FCM_SERVICE:
            require(not fcm_service_found, "Duplicate FCM messaging service")
            fcm_service_found = True
            filters = component.findall("intent-filter")
            require(
                component.tag == "service"
                and component.get(A + "exported") == "false"
                and len(filters) == 1
                and not filters[0].attrib
                and len(filters[0]) == 1
                and [e.attrib for e in filters[0].findall("action")]
                == [{A + "name": "com.google.firebase.MESSAGING_EVENT"}],
                "FCM messaging service must remain private with only MESSAGING_EVENT",
            )
        if name == WIDGET_REMOTE_VIEWS_SERVICE:
            require(not widget_remote_service_found, "Duplicate widget RemoteViewsService")
            widget_remote_service_found = True
            require(
                component.tag == "service"
                and component.get(A + "exported") == "false"
                and component.get(A + "permission") == "android.permission.BIND_REMOTEVIEWS"
                and len(component) == 0,
                "Widget RemoteViewsService must remain private with BIND_REMOTEVIEWS and no filters",
            )
        if name == SHARED:
            require(not shared_found, "Duplicate SDK shared-session provider")
            shared_found = True
            require(component.tag == "provider" and component.get(A + "enabled") == "false" and
                    component.get(A + "exported") == "false" and
                    component.get(A + "grantUriPermissions") == "false" and
                    component.get(A + "authorities") == f"{package}.clerk.shared-session-sync",
                    "SDK shared-session provider must remain private and disabled")
        public = component.get(A + "exported") == "true" or (
            component.get(A + "exported") is None and component.findall("intent-filter")
        )
        if not public:
            continue
        key = (component.tag, name)
        require(key in expected and key not in found, f"Unreviewed public entry: {key}")
        found.add(key)
        if name == SSO:
            filters = component.findall("intent-filter")
            require(len(filters) == 2, "Unexpected Clerk callback filters")
            hosts = set()
            for intent in filters:
                require(not intent.attrib and len(intent) == 4, "Unexpected callback filter shape")
                require([e.attrib for e in intent.findall("action")] == [{A + "name": "android.intent.action.VIEW"}], "Unexpected callback action")
                require({e.get(A + "name") for e in intent.findall("category")} == {
                    "android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"
                }, "Unexpected callback categories")
                data = intent.findall("data")
                require(len(data) == 1, "Unexpected callback data filters")
                host = data[0].get(A + "host")
                require(data[0].attrib == {A + "host": host, A + "scheme": "clerk"}, "Unexpected callback URL")
                hosts.add(host)
            require(hosts == {f"{package}.callback", f"{package}.oauth"}, "Callback escaped its package")
        elif name == PROFILE:
            require(component.get(A + "permission") == "android.permission.DUMP", "Profile installer permission changed")
        elif name == FCM_RECEIVER:
            require(
                component.get(A + "permission") == "com.google.android.c2dm.permission.SEND",
                "FCM receiver permission changed",
            )
            filters = component.findall("intent-filter")
            require(len(filters) == 1 and not filters[0].attrib and len(filters[0]) == 1,
                    "Unexpected FCM receiver filter shape")
            require(
                [e.attrib for e in filters[0].findall("action")]
                == [{A + "name": "com.google.android.c2dm.intent.RECEIVE"}],
                "Unexpected FCM receiver action",
            )
        elif name == REVOCATION:
            require(component.get(A + "permission") == "com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION", "Revocation service permission changed")
            require(not component.findall("intent-filter"), "Unexpected revocation intent filters")
        elif name == CONNECTOR_CALLBACK:
            filters = component.findall("intent-filter")
            require(len(component) == 2 and len(filters) == 2, "Unexpected connector callback filters")
            https_found = False
            scheme_found = False
            for intent in filters:
                require(len(intent) == 4, "Unexpected connector callback filter shape")
                require(not any(len(child) for child in intent), "Unexpected nested connector callback filter elements")
                require(
                    [e.attrib for e in intent.findall("action")] == [{A + "name": "android.intent.action.VIEW"}],
                    "Unexpected connector callback action",
                )
                require(
                    {e.get(A + "name") for e in intent.findall("category")}
                    == {
                        "android.intent.category.DEFAULT",
                        "android.intent.category.BROWSABLE",
                    },
                    "Unexpected connector callback categories",
                )
                data = intent.findall("data")
                require(len(data) == 1, "Unexpected connector callback data filters")
                if intent.attrib == {A + "autoVerify": "true"} and data[0].attrib == {
                    A + "scheme": "https",
                    A + "host": "app.okou.ai",
                    A + "path": "/native/connector-authorization",
                }:
                    require(not https_found, "Duplicate connector callback HTTPS filter")
                    https_found = True
                elif not intent.attrib and data[0].attrib == {
                    A + "scheme": "ai.okou.android",
                    A + "host": "connector-authorization",
                }:
                    require(not scheme_found, "Duplicate connector callback scheme filter")
                    scheme_found = True
                else:
                    raise ValueError("Unexpected connector callback route")
            require(https_found and scheme_found, "Missing required connector callback filters")
        elif name == SHARE:
            filters = component.findall("intent-filter")
            require(len(filters) == 2, "Unexpected share entry filters")
            actions = set()
            for intent in filters:
                require(not intent.attrib and len(intent) == 3, "Unexpected share filter shape")
                require(not any(len(child) for child in intent), "Unexpected nested share filter elements")
                intent_actions = [e.attrib for e in intent.findall("action")]
                require(len(intent_actions) == 1 and set(intent_actions[0]) == {A + "name"}, "Unexpected share action")
                require([e.attrib for e in intent.findall("category")] == [{A + "name": "android.intent.category.DEFAULT"}], "Unexpected share categories")
                require([e.attrib for e in intent.findall("data")] == [{A + "mimeType": "*/*"}], "Unexpected share data filter")
                actions.add(intent_actions[0][A + "name"])
            require(actions == {"android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"}, "Share entry must declare SEND and SEND_MULTIPLE")
        elif name in QS_TILE_SERVICES:
            require(
                component.get(A + "permission") == "android.permission.BIND_QUICK_SETTINGS_TILE",
                "Quick Settings tile permission changed",
            )
            filters = component.findall("intent-filter")
            require(
                len(component) == 1 and len(filters) == 1 and not filters[0].attrib and len(filters[0]) == 1,
                "Unexpected Quick Settings tile filter shape",
            )
            require(
                not any(len(child) for child in filters[0]),
                "Unexpected nested Quick Settings tile filter elements",
            )
            require(
                [e.attrib for e in filters[0].findall("action")]
                == [{A + "name": "android.service.quicksettings.action.QS_TILE"}],
                "Unexpected Quick Settings tile action",
            )
        elif name in WIDGET_PROVIDERS:
            filters = component.findall("intent-filter")
            metadata = component.findall("meta-data")
            require(
                len(component) == 2
                and len(filters) == 1
                and not filters[0].attrib
                and len(filters[0]) == 1
                and not any(len(child) for child in filters[0]),
                "Unexpected widget provider filter shape",
            )
            require(
                [e.attrib for e in filters[0].findall("action")]
                == [{A + "name": "android.appwidget.action.APPWIDGET_UPDATE"}],
                "Unexpected widget provider action",
            )
            require(
                len(metadata) == 1
                and not len(metadata[0])
                and metadata[0].attrib == {
                    A + "name": "android.appwidget.provider",
                    A + "resource": WIDGET_PROVIDERS[name],
                },
                "Unexpected widget provider metadata",
            )
        elif name == "androidx.activity.ComponentActivity":
            require(not component.findall("intent-filter"), "Unexpected debug activity intent filters")
        else:
            filters = component.findall("intent-filter")
            metadata = component.findall("meta-data")
            require(len(component) == 2 and len(filters) == 1 and len(filters[0]) == 2, "Unexpected launcher filter shape")
            require([e.attrib for e in filters[0].findall("action")] == [{A + "name": "android.intent.action.MAIN"}], "Unexpected launcher action")
            require([e.attrib for e in filters[0].findall("category")] == [{A + "name": "android.intent.category.LAUNCHER"}], "Unexpected launcher category")
            require(
                len(metadata) == 1
                and not len(metadata[0])
                and metadata[0].attrib == {
                    A + "name": "android.app.shortcuts",
                    A + "resource": "@xml/shortcuts",
                },
                "Unexpected launcher shortcuts metadata",
            )
    require(found == expected, f"Merged public entries changed: {found ^ expected}")
    require(shared_found, "Clerk initialization requires its disabled provider to be registered")
    require(fcm_service_found, "Missing private FCM messaging service")
    require(widget_remote_service_found, "Missing private widget RemoteViewsService")


if __name__ == "__main__":
    try:
        audit(Path(sys.argv[1]), sys.argv[2], sys.argv[3])
    except (ValueError, OSError, ET.ParseError) as error:
        sys.exit(f"Android authentication manifest audit failed: {error}")
    print("Merged Android authentication entries and APK permissions audited")
