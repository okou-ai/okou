"""Regression coverage for the merged-manifest authentication boundary."""

import copy
from pathlib import Path
import runpy
import tempfile
import unittest
import xml.etree.ElementTree as ET

policy = runpy.run_path(str(Path(__file__).with_name("check-auth-manifest.py")))
A = policy["A"]


def fixture(package, dropbox_app_key=""):
    root = ET.Element("manifest", {"package": package})
    app = ET.SubElement(root, "application", {A + "allowBackup": "false"})
    ET.SubElement(app, "provider", {A + "name": policy["SHARED"], A + "exported": "false",
                                  A + "enabled": "false", A + "grantUriPermissions": "false",
                                  A + "authorities": package + ".clerk.shared-session-sync"})
    updates = ET.SubElement(app, "provider", {A + "name": policy["UPDATES"], A + "exported": "false",
                            A + "grantUriPermissions": "true", A + "authorities": package + ".updates"})
    ET.SubElement(updates, "meta-data", {A + "name": "android.support.FILE_PROVIDER_PATHS",
                                       A + "resource": "@xml/update_paths"})
    launcher = ET.SubElement(app, "activity", {A + "name": "ai.okou.android.MainActivity", A + "exported": "true"})
    route = ET.SubElement(launcher, "intent-filter")
    ET.SubElement(route, "action", {A + "name": "android.intent.action.MAIN"})
    ET.SubElement(route, "category", {A + "name": "android.intent.category.LAUNCHER"})
    ET.SubElement(launcher, "meta-data", {
        A + "name": "android.app.shortcuts",
        A + "resource": "@xml/shortcuts",
    })
    for tile_name in [policy["QS_NEW_CHAT_TILE"], policy["QS_VOICE_TILE"]]:
        tile = ET.SubElement(app, "service", {
            A + "name": tile_name,
            A + "exported": "true",
            A + "permission": "android.permission.BIND_QUICK_SETTINGS_TILE",
        })
        tile_filter = ET.SubElement(tile, "intent-filter")
        ET.SubElement(tile_filter, "action", {A + "name": "android.service.quicksettings.action.QS_TILE"})
    for widget_name, widget_xml in policy["WIDGET_PROVIDERS"].items():
        widget = ET.SubElement(app, "receiver", {
            A + "name": widget_name,
            A + "exported": "true",
        })
        widget_filter = ET.SubElement(widget, "intent-filter")
        ET.SubElement(widget_filter, "action", {A + "name": "android.appwidget.action.APPWIDGET_UPDATE"})
        ET.SubElement(widget, "meta-data", {
            A + "name": "android.appwidget.provider",
            A + "resource": widget_xml,
        })
    ET.SubElement(app, "service", {
        A + "name": policy["WIDGET_REMOTE_VIEWS_SERVICE"],
        A + "exported": "false",
        A + "permission": "android.permission.BIND_REMOTEVIEWS",
    })
    callback = ET.SubElement(app, "activity", {A + "name": policy["CONNECTOR_CALLBACK"], A + "exported": "true"})
    https_route = ET.SubElement(callback, "intent-filter", {A + "autoVerify": "true"})
    ET.SubElement(https_route, "action", {A + "name": "android.intent.action.VIEW"})
    for category in ["DEFAULT", "BROWSABLE"]:
        ET.SubElement(https_route, "category", {A + "name": "android.intent.category." + category})
    ET.SubElement(https_route, "data", {
        A + "scheme": "https",
        A + "host": "app.okou.ai",
        A + "path": "/native/connector-authorization",
    })
    scheme_route = ET.SubElement(callback, "intent-filter")
    ET.SubElement(scheme_route, "action", {A + "name": "android.intent.action.VIEW"})
    for category in ["DEFAULT", "BROWSABLE"]:
        ET.SubElement(scheme_route, "category", {A + "name": "android.intent.category." + category})
    ET.SubElement(scheme_route, "data", {
        A + "scheme": "ai.okou.android",
        A + "host": "connector-authorization",
    })
    if dropbox_app_key:
        dropbox_route = ET.SubElement(callback, "intent-filter")
        ET.SubElement(dropbox_route, "action", {A + "name": "android.intent.action.VIEW"})
        for category in ["DEFAULT", "BROWSABLE"]:
            ET.SubElement(dropbox_route, "category", {A + "name": "android.intent.category." + category})
        ET.SubElement(dropbox_route, "data", {A + "scheme": "db-" + dropbox_app_key})
    share = ET.SubElement(app, "activity", {A + "name": policy["SHARE"], A + "exported": "true"})
    for action in ["SEND", "SEND_MULTIPLE"]:
        route = ET.SubElement(share, "intent-filter")
        ET.SubElement(route, "action", {A + "name": "android.intent.action." + action})
        ET.SubElement(route, "category", {A + "name": "android.intent.category.DEFAULT"})
        ET.SubElement(route, "data", {A + "mimeType": "*/*"})
    receiver = ET.SubElement(app, "activity", {A + "name": policy["SSO"], A + "exported": "true"})
    for suffix in ["callback", "oauth"]:
        route = ET.SubElement(receiver, "intent-filter")
        ET.SubElement(route, "action", {A + "name": "android.intent.action.VIEW"})
        for category in ["DEFAULT", "BROWSABLE"]:
            ET.SubElement(route, "category", {A + "name": "android.intent.category." + category})
        ET.SubElement(route, "data", {A + "scheme": "clerk", A + "host": package + "." + suffix})
    ET.SubElement(app, "receiver", {A + "name": policy["PROFILE"], A + "exported": "true", A + "permission": "android.permission.DUMP"})
    fcm_receiver = ET.SubElement(app, "receiver", {
        A + "name": policy["FCM_RECEIVER"],
        A + "exported": "true",
        A + "permission": "com.google.android.c2dm.permission.SEND",
    })
    fcm_filter = ET.SubElement(fcm_receiver, "intent-filter")
    ET.SubElement(fcm_filter, "action", {A + "name": "com.google.android.c2dm.intent.RECEIVE"})
    fcm_service = ET.SubElement(app, "service", {A + "name": policy["FCM_SERVICE"], A + "exported": "false"})
    service_filter = ET.SubElement(fcm_service, "intent-filter")
    ET.SubElement(service_filter, "action", {A + "name": "com.google.firebase.MESSAGING_EVENT"})
    ET.SubElement(app, "service", {A + "name": policy["REVOCATION"], A + "exported": "true", A + "permission": "com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION"})
    if package.endswith(".debug"):
        ET.SubElement(app, "activity", {A + "name": "androidx.activity.ComponentActivity", A + "exported": "true"})
    return root


class AuthenticationManifestTest(unittest.TestCase):
    def audit(self, root, package, dropbox_app_key=""):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "AndroidManifest.xml"
            ET.ElementTree(root).write(path)
            policy["audit"](path, package, dropbox_app_key=dropbox_app_key)

    def test_exact_release_and_debug_routes(self):
        for package in ["ai.okou.android", "ai.okou.android.debug"]:
            self.audit(fixture(package), package)
            self.audit(fixture(package, dropbox_app_key="dropboxKey123"), package, dropbox_app_key="dropboxKey123")

    def test_dropbox_callback_scheme_fails_closed_on_mismatch(self):
        with_key = fixture("ai.okou.android", dropbox_app_key="dropboxKey123")
        with self.assertRaises(ValueError):
            self.audit(with_key, "ai.okou.android")
        with self.assertRaises(ValueError):
            self.audit(with_key, "ai.okou.android", dropbox_app_key="otherKey999")
        with self.assertRaises(ValueError):
            self.audit(fixture("ai.okou.android"), "ai.okou.android", dropbox_app_key="dropboxKey123")
        extra_attr = copy.deepcopy(with_key)
        callback = next(
            a for a in extra_attr.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        callback.findall("intent-filter")[2].find("data").set(A + "host", "1")
        with self.assertRaises(ValueError):
            self.audit(extra_attr, "ai.okou.android", dropbox_app_key="dropboxKey123")

    def test_private_sdk_initializers_are_rejected(self):
        for package in ["ai.okou.android", "ai.okou.android.debug"]:
            for name in (
                "com.google.firebase.provider.FirebaseInitProvider",
                "io.sentry.android.core.SentryInitProvider",
                "io.sentry.android.core.SentryPerformanceProvider",
            ):
                with self.subTest(package=package, provider=name):
                    root = fixture(package)
                    ET.SubElement(root.find("application"), "provider", {A + "name": name, A + "exported": "false"})
                    with self.assertRaises(ValueError):
                        self.audit(root, package)

    def test_dtd_and_entity_input_is_rejected_before_parsing(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "AndroidManifest.xml"
            path.write_text('<!DOCTYPE manifest [<!ENTITY injected "value">]><manifest>&injected;</manifest>')
            with self.assertRaisesRegex(ValueError, "DTD/entity"):
                policy["audit"](path, "ai.okou.android")

    def test_extra_entries_wrong_routes_permissions_and_backup_fail_closed(self):
        base = fixture("ai.okou.android")
        mutations = []
        changed = copy.deepcopy(base)
        ET.SubElement(changed.find("application"), "activity", {A + "name": "Unknown", A + "exported": "true"})
        mutations.append(changed)
        changed = copy.deepcopy(base)
        changed.find("application/provider").set(A + "enabled", "true")
        mutations.append(changed)
        for field, value in [("scheme", "https"), ("host", "other-app.oauth"), ("pathPrefix", "/")]:
            changed = copy.deepcopy(base)
            sso_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == policy["SSO"])
            sso_activity.find(".//data").set(A + field, value)
            mutations.append(changed)
        changed = copy.deepcopy(base)
        for receiver in changed.findall("application/receiver"):
            if receiver.get(A + "name") == policy["PROFILE"]:
                receiver.attrib.pop(A + "permission")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        changed.find("application").set(A + "allowBackup", "true")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        ET.SubElement(changed.find("application"), "activity", {A + "name": "androidx.activity.ComponentActivity", A + "exported": "true"})
        mutations.append(changed)
        changed = copy.deepcopy(base)
        callback_activity = next(
            a for a in changed.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        callback_activity.find("intent-filter/data").set(A + "pathPrefix", "/")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        callback_activity = next(
            a for a in changed.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        callback_activity.find("intent-filter/data").set(A + "host", "evil.example")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        callback_activity = next(
            a for a in changed.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        callback_activity.find("intent-filter").attrib.pop(A + "autoVerify")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        callback_activity = next(
            a for a in changed.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        callback_activity.findall("intent-filter")[1].find("data").set(A + "scheme", "https")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        callback_activity = next(
            a for a in changed.findall("application/activity") if a.get(A + "name") == policy["CONNECTOR_CALLBACK"]
        )
        changed.find("application").remove(callback_activity)
        mutations.append(changed)
        changed = copy.deepcopy(base)
        share_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == policy["SHARE"])
        share_activity.find("intent-filter/data").set(A + "scheme", "https")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        share_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == policy["SHARE"])
        share_activity.find("intent-filter/action").set(A + "name", "android.intent.action.VIEW")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        share_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == policy["SHARE"])
        changed.find("application").remove(share_activity)
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for receiver in changed.findall("application/receiver"):
            if receiver.get(A + "name") == policy["FCM_RECEIVER"]:
                receiver.attrib.pop(A + "permission")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for receiver in changed.findall("application/receiver"):
            if receiver.get(A + "name") == policy["FCM_RECEIVER"]:
                ET.SubElement(receiver.find("intent-filter"), "action", {A + "name": "android.intent.action.VIEW"})
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for service in changed.findall("application/service"):
            if service.get(A + "name") == policy["FCM_SERVICE"]:
                service.set(A + "exported", "true")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        app_node = changed.find("application")
        for service in list(app_node.findall("service")):
            if service.get(A + "name") == policy["FCM_SERVICE"]:
                app_node.remove(service)
        mutations.append(changed)
        changed = copy.deepcopy(base)
        launcher_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == "ai.okou.android.MainActivity")
        launcher_activity.find("meta-data").set(A + "resource", "@xml/other_shortcuts")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        launcher_activity = next(a for a in changed.findall("application/activity") if a.get(A + "name") == "ai.okou.android.MainActivity")
        launcher_activity.remove(launcher_activity.find("meta-data"))
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for service in changed.findall("application/service"):
            if service.get(A + "name") == policy["QS_NEW_CHAT_TILE"]:
                service.attrib.pop(A + "permission")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for service in changed.findall("application/service"):
            if service.get(A + "name") == policy["QS_VOICE_TILE"]:
                service.find("intent-filter/action").set(A + "name", "android.intent.action.VIEW")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        app_node = changed.find("application")
        for service in list(app_node.findall("service")):
            if service.get(A + "name") == policy["QS_VOICE_TILE"]:
                app_node.remove(service)
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for receiver in changed.findall("application/receiver"):
            if receiver.get(A + "name") == policy["WIDGET_QUICK_CAPTURE"]:
                receiver.find("meta-data").set(A + "resource", "@xml/other_widget")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for receiver in changed.findall("application/receiver"):
            if receiver.get(A + "name") == policy["WIDGET_STATUS_CHATS"]:
                receiver.find("intent-filter/action").set(A + "name", "android.intent.action.VIEW")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for service in changed.findall("application/service"):
            if service.get(A + "name") == policy["WIDGET_REMOTE_VIEWS_SERVICE"]:
                service.set(A + "exported", "true")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        for service in changed.findall("application/service"):
            if service.get(A + "name") == policy["WIDGET_REMOTE_VIEWS_SERVICE"]:
                service.attrib.pop(A + "permission")
        mutations.append(changed)
        changed = copy.deepcopy(base)
        app_node = changed.find("application")
        for service in list(app_node.findall("service")):
            if service.get(A + "name") == policy["WIDGET_REMOTE_VIEWS_SERVICE"]:
                app_node.remove(service)
        mutations.append(changed)
        for changed in mutations:
            with self.subTest(manifest=ET.tostring(changed)):
                with self.assertRaises(ValueError):
                    self.audit(changed, "ai.okou.android")


if __name__ == "__main__":
    unittest.main()
