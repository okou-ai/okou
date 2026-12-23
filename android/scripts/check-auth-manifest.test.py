"""Regression coverage for the merged-manifest authentication boundary."""

import copy
from pathlib import Path
import runpy
import tempfile
import unittest
import xml.etree.ElementTree as ET

policy = runpy.run_path(str(Path(__file__).with_name("check-auth-manifest.py")))
A = policy["A"]


def fixture(package):
    root = ET.Element("manifest", {"package": package})
    for name in ("REQUEST_INSTALL_PACKAGES", "UPDATE_PACKAGES_WITHOUT_USER_ACTION"):
        ET.SubElement(root, "uses-permission", {A + "name": "android.permission." + name})
    app = ET.SubElement(root, "application", {A + "allowBackup": "false"})
    ET.SubElement(app, "provider", {A + "name": policy["SHARED"], A + "exported": "false",
                                  A + "enabled": "false", A + "grantUriPermissions": "false",
                                  A + "authorities": package + ".clerk.shared-session-sync"})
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
    def audit(self, root, package, build_type=None):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "AndroidManifest.xml"
            ET.ElementTree(root).write(path)
            policy["audit"](path, package, build_type or ("debug" if package.endswith(".debug") else "release"))

    def test_exact_release_and_debug_routes(self):
        for package in ["ai.okou.android", "ai.okou.android.debug"]:
            self.audit(fixture(package), package)

    def test_play_and_website_share_a_package_but_only_website_can_install_apks(self):
        package = "ai.okou.android"
        root = fixture(package)
        for node in root.findall("uses-permission"):
            root.remove(node)
        self.audit(root, package, "play")
        for name in ("REQUEST_INSTALL_PACKAGES", "UPDATE_PACKAGES_WITHOUT_USER_ACTION"):
            for tag in ("uses-permission", "uses-permission-sdk-23"):
                with self.subTest(name=name, tag=tag):
                    node = ET.SubElement(root, tag, {A + "name": "android.permission." + name})
                    for variant in ("play", "release"):
                        with self.assertRaisesRegex(ValueError, "APK installation permissions"):
                            self.audit(root, package, variant)
                    root.remove(node)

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
                policy["audit"](path, "ai.okou.android", "release")

    def test_extra_entries_wrong_routes_permissions_and_backup_fail_closed(self):
        base = fixture("ai.okou.android")
        mutations = []
        def variant():
            changed = copy.deepcopy(base)
            mutations.append(changed)
            return changed

        def application():
            return variant().find("application")

        def component(name, *, remove=False):
            app = application()
            target = next(child for child in app if child.get(A + "name") == policy[name])
            if remove:
                app.remove(target)
            return target

        for name in ("Unknown", "androidx.activity.ComponentActivity"):
            ET.SubElement(application(), "activity", {A + "name": name, A + "exported": "true"})
        application().find("provider").set(A + "enabled", "true")
        application().set(A + "allowBackup", "true")
        for field, value in [("scheme", "https"), ("host", "other-app.oauth"), ("pathPrefix", "/")]:
            component("SSO").find(".//data").set(A + field, value)

        for field, value in [("pathPrefix", "/"), ("host", "evil.example")]:
            component("CONNECTOR_CALLBACK").find("intent-filter/data").set(A + field, value)
        component("CONNECTOR_CALLBACK").find("intent-filter").attrib.pop(A + "autoVerify")
        component("CONNECTOR_CALLBACK").findall("intent-filter")[1].find("data").set(A + "scheme", "https")
        component("SHARE").find("intent-filter/data").set(A + "scheme", "https")
        view = "android.intent.action.VIEW"
        for name in ("SHARE", "QS_VOICE_TILE", "WIDGET_STATUS_CHATS"):
            component(name).find("intent-filter/action").set(A + "name", view)
        ET.SubElement(component("FCM_RECEIVER").find("intent-filter"), "action", {A + "name": view})
        component("WIDGET_QUICK_CAPTURE").find("meta-data").set(A + "resource", "@xml/other_widget")

        for name in ("PROFILE", "FCM_RECEIVER", "QS_NEW_CHAT_TILE", "WIDGET_REMOTE_VIEWS_SERVICE"):
            component(name).attrib.pop(A + "permission")
        for name in ("FCM_SERVICE", "WIDGET_REMOTE_VIEWS_SERVICE"):
            component(name).set(A + "exported", "true")
        for name in ("CONNECTOR_CALLBACK", "SHARE", "FCM_SERVICE", "QS_VOICE_TILE", "WIDGET_REMOTE_VIEWS_SERVICE"):
            component(name, remove=True)

        def launcher():
            return next(a for a in application().findall("activity") if a.get(A + "name") == "ai.okou.android.MainActivity")

        launcher().find("meta-data").set(A + "resource", "@xml/other_shortcuts")
        activity = launcher()
        activity.remove(activity.find("meta-data"))

        for changed in mutations:
            with self.subTest(manifest=ET.tostring(changed)):
                with self.assertRaises(ValueError):
                    self.audit(changed, "ai.okou.android")


if __name__ == "__main__":
    unittest.main()
