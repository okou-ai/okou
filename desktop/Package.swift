// swift-tools-version: 6.2
import PackageDescription

let package = Package(
  name: "OkouDesktop",
  platforms: [.macOS(.v14)],
  products: [.library(name: "OkouCore", targets: ["OkouCore"])],
  dependencies: [
    .package(url: "https://github.com/getsentry/sentry-cocoa.git", exact: "9.30.0"),
    .package(url: "https://github.com/jpsim/Yams.git", exact: "6.4.1"),
  ],
  targets: [
    .target(
      name: "OkouCore",
      dependencies: [
        .product(name: "Sentry", package: "sentry-cocoa"),
        .product(name: "Yams", package: "Yams"),
      ],
      path: "Okou/Core"),
    .target(
      name: "ScreenClipboard",
      dependencies: ["OkouCore"],
      path: "ScreenHelper",
      exclude: ["Capture.swift"]),
    .target(
      name: "ChromeSetupUI",
      dependencies: ["OkouCore"],
      path: "Okou/App/ChromeSetup",
      resources: [.process("Artwork")]),
    .target(
      name: "ComputerDashboardUI",
      dependencies: ["OkouCore"],
      path: "Okou/App/Computers/Dashboard"),
    .target(
      name: "ComputerSessionUI",
      dependencies: ["OkouCore"],
      path: "Okou/App/Computers/Session"),
    .testTarget(
      name: "OkouCoreTests",
      dependencies: [
        "OkouCore", "ScreenClipboard", "ChromeSetupUI", "ComputerDashboardUI", "ComputerSessionUI",
        .product(name: "Sentry", package: "sentry-cocoa"),
      ]),
  ],
  swiftLanguageModes: [.v6]
)
