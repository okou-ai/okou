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
    for name in policy["PHONE_HOST_PERMISSIONS"]:
        ET.SubElement(root, "uses-permission", {A + "name": name})
    app = ET.SubElement(root, "application", {A + "allowBackup": "false"})
    ET.SubElement(app, "provider", {A + "name": policy["SHARED"], A + "exported": "false",
                                  A + "enabled": "false", A + "grantUriPermissions": "false",
                                  A + "authorities": package + ".clerk.shared-session-sync"})
    def component(tag, name, *, exported="true", permission=None):
        attrs = {A + "name": name, A + "exported": exported}
        if permission:
            attrs[A + "permission"] = permission
        return ET.SubElement(app, tag, attrs)

    def route(owner, action, *categories, verify=False, **data):
        target = ET.SubElement(owner, "intent-filter", {A + "autoVerify": "true"} if verify else {})
        ET.SubElement(target, "action", {A + "name": action})
        for category in categories:
            ET.SubElement(target, "category", {A + "name": "android.intent.category." + category})
        if data:
            ET.SubElement(target, "data", {A + key: value for key, value in data.items()})

    def browsable(owner, scheme, host, **options):
        route(owner, "android.intent.action.VIEW", "DEFAULT", "BROWSABLE", scheme=scheme, host=host, **options)

    launcher = component("activity", "ai.okou.android.MainActivity")
    route(launcher, "android.intent.action.MAIN", "LAUNCHER")
    ET.SubElement(launcher, "meta-data", {A + "name": "android.app.shortcuts", A + "resource": "@xml/shortcuts"})
    for tile_name in (policy["QS_NEW_CHAT_TILE"], policy["QS_VOICE_TILE"]):
        tile = component("service", tile_name, permission="android.permission.BIND_QUICK_SETTINGS_TILE")
        route(tile, "android.service.quicksettings.action.QS_TILE")
    for widget_name, widget_xml in policy["WIDGET_PROVIDERS"].items():
        widget = component("receiver", widget_name)
        route(widget, "android.appwidget.action.APPWIDGET_UPDATE")
        ET.SubElement(widget, "meta-data", {A + "name": "android.appwidget.provider", A + "resource": widget_xml})
    component("service", policy["WIDGET_REMOTE_VIEWS_SERVICE"],
              exported="false", permission="android.permission.BIND_REMOTEVIEWS")
    phone = component("service", policy["PHONE_HOST_SERVICE"], exported="false")
    phone.set(A + "foregroundServiceType", "specialUse")
    callback = component("activity", policy["CONNECTOR_CALLBACK"])
    browsable(callback, "https", "app.okou.ai", path="/native/connector-authorization", verify=True)
    browsable(callback, "ai.okou.android", "connector-authorization")
    share = component("activity", policy["SHARE"])
    for action in ("SEND", "SEND_MULTIPLE"):
        route(share, "android.intent.action." + action, "DEFAULT", mimeType="*/*")
    receiver = component("activity", policy["SSO"])
    for suffix in ("callback", "oauth"):
        browsable(receiver, "clerk", package + "." + suffix)
    component("receiver", policy["PROFILE"], permission="android.permission.DUMP")
    fcm = component("receiver", policy["FCM_RECEIVER"], permission="com.google.android.c2dm.permission.SEND")
    route(fcm, "com.google.android.c2dm.intent.RECEIVE")
    route(component("service", policy["FCM_SERVICE"], exported="false"), "com.google.firebase.MESSAGING_EVENT")
    component("service", policy["REVOCATION"],
              permission="com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION")
    if package.endswith(".debug"):
        component("activity", "androidx.activity.ComponentActivity")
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
            if node.get(A + "name") in policy["APK_PERMISSIONS"]:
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

    def test_background_host_requires_the_special_use_permission(self):
        package = "ai.okou.android"
        root = fixture(package)
        root.remove(root.find(f"uses-permission[@{A}name='android.permission.FOREGROUND_SERVICE_SPECIAL_USE']"))
        with self.assertRaisesRegex(ValueError, "phone host permissions"):
            self.audit(root, package)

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
        component("PHONE_HOST_SERVICE").attrib.pop(A + "foregroundServiceType")
        for name in ("FCM_SERVICE", "WIDGET_REMOTE_VIEWS_SERVICE", "PHONE_HOST_SERVICE"):
            component(name).set(A + "exported", "true")
        for name in ("CONNECTOR_CALLBACK", "SHARE", "FCM_SERVICE", "QS_VOICE_TILE",
                     "WIDGET_REMOTE_VIEWS_SERVICE", "PHONE_HOST_SERVICE"):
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
