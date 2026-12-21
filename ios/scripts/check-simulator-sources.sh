#!/usr/bin/env bash
set -euo pipefail

xcodebuild -version
xcrun swift-format lint --strict --parallel --recursive ios/Okou ios/OkouTests ios/Push ios/Widgets ios/Share
plutil -lint ios/Okou/Resources/Info.plist ios/Okou/Resources/Okou.entitlements ios/NotificationExtension/Info.plist ios/NotificationExtension/NotificationExtension.entitlements ios/Share/Info.plist ios/Share/OkouShare.entitlements ios/Widgets/Info.plist ios/Widgets/OkouWidgets.entitlements ios/Okou.xcodeproj/project.pbxproj
