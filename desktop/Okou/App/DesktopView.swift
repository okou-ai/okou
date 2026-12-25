import AppKit
import OkouCore
import SwiftUI

struct DesktopView: View {
  static let titlebarExtension: CGFloat = 4
  @Environment(\.displayScale) private var displayScale
  @ObservedObject var model: DesktopModel
  @State private var showConnectionGuide = false
  @State private var hoveringOpenOkou = false
  @State private var selectedLogId: String?
  @State private var selectedThreadFilter: LogsThreadFilter = .all
  @State private var logSearchQuery = ""
  @State private var selectedDetailTab: LogDetailTab = .output
  @State private var hoveredLogId: String?
  @State private var hoveredThreadFilter: LogsThreadFilter?
  @State private var hoveredCollapseDetail = false
  @State private var copiedLogId: String?
  @State private var copiedCommandLogId: String?
  @State private var logsSidebarDragStartWidth: CGFloat?
  @State private var logsSidebarDragWidth: CGFloat?
  @State private var isHoveringLogsSidebarDivider = false
  @State private var logsDetailDragStartHeight: CGFloat?
  @State private var logsDetailDragHeight: CGFloat?
  @State private var isHoveringLogsDetailDivider = false
  @State private var importAttempt = 0
  private var pendingProject: DesktopOnboarding? {
    guard let setup = model.onboarding, !setup.finished, setup.folder != nil else { return nil }
    return setup
  }

  var body: some View {
    VStack(spacing: 0) {
      Color(nsColor: .windowBackgroundColor).frame(height: Self.titlebarExtension)
        .overlay(alignment: .bottom) {
          Divider()
        }
      Group {
        if model.compatibility.required {
          requiredUpgrade
        } else if model.preparing {
          VStack(spacing: 18) {
            BrandImage(name: "symbol").frame(width: 92, height: 92)
            ProgressView().controlSize(.small)
            if let notice = model.connectionNotice {
              Text(notice).multilineTextAlignment(.center).frame(maxWidth: 320)
              Button("Details") { model.showDiagnostics = true }
            } else {
              Text("Connecting to Okou…").font(.system(size: 18, weight: .semibold))
            }
          }.frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if model.windowMode == .computers && model.canShow(.computers) {
          ComputersView(model: model, directory: model.computers)
        } else if model.ready && model.windowMode == .logs {
          VStack(spacing: 0) {
            logsView
            footerBar.padding(.horizontal, 20)
          }
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if model.ready && model.windowMode == .settings {
          settingsView
        } else {
          GeometryReader { geometry in
            ScrollView {
              VStack(spacing: model.onboarding == nil ? 16 : 12) {
                if model.ready {
                  hero(height: geometry.size.height - 20).frame(minHeight: 460)
                } else {
                  accountCard
                  if model.signedIn && model.organization != nil {
                    if let setup = model.onboarding, !setup.finished,
                      !model.preferences.bool("connectionGuideShown")
                    {
                      DesktopOnboardingView(setup: setup)
                        .id(ObjectIdentifier(setup))
                        .disabled(model.busy)
                    }
                    permissionCard
                  }
                }
                if let error = model.connectionNotice ?? model.error ?? model.runtime.lastError {
                  HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.circle").foregroundStyle(.orange)
                    Text(error).frame(maxWidth: .infinity, alignment: .leading)
                    Button("Details") { model.showDiagnostics = true }
                  }.font(.system(size: 13)).padding(10)
                    .background(
                      Color.orange.opacity(0.12),
                      in: RoundedRectangle(cornerRadius: 7))
                }
              }
              .padding(.horizontal, 20).padding(.top, 20)
              .padding(.bottom, model.ready ? 0 : 20)
              .frame(
                minHeight: model.ready ? geometry.size.height : 0,
                alignment: .top)
            }
          }
        }
      }
    }
    .sheet(isPresented: $model.showWorkspaces) { WorkspacePicker(model: model) }
    .sheet(isPresented: $model.showDiagnostics) { diagnostics }
  }
  private var requiredUpgrade: some View {
    VStack(spacing: 20) {
      BrandImage(name: "symbol").frame(width: 76, height: 76)
      VStack(spacing: 10) {
        Text("Update Okou to continue").font(.system(size: 28, weight: .semibold))
        Text(
          "Okou will finish any running command, then update and restart automatically."
        )
        .foregroundStyle(.secondary).multilineTextAlignment(.center).lineSpacing(4)
        if let minimum = model.compatibility.minimumSupportedVersion {
          Text("Installed \(model.version) · Requires \(minimum) or later")
            .font(.system(size: 12)).foregroundStyle(.secondary)
        }
      }
      VStack(spacing: 12) {
        if !model.upgradePhase.failed {
          if let progress = model.upgradePhase.progress {
            ProgressView(value: progress)
          } else {
            ProgressView().controlSize(.small)
          }
        }
        Text(model.upgradePhase.label).font(.system(size: 13))
          .foregroundStyle(.secondary).multilineTextAlignment(.center)
        if model.upgradePhase.failed {
          HStack(spacing: 12) {
            Button("Retry update") { model.retryRequiredUpgrade() }
              .buttonStyle(.borderedProminent).disabled(model.compatibilityChecking)
            Button("Download latest") { model.downloadLatest() }
          }
        }
      }.padding(20).frame(maxWidth: .infinity).card()
    }.frame(maxWidth: 460).padding(40).frame(maxWidth: .infinity, maxHeight: .infinity)
  }
  private var accountCard: some View {
    VStack(alignment: .leading, spacing: 12) {
      kicker(1, "Account", ready: model.signedIn && model.organization != nil)
      if model.signedIn, let organization = model.organization {
        HStack {
          VStack(alignment: .leading, spacing: 3) {
            Text(model.email).fontWeight(.semibold)
            Text(organization).foregroundStyle(.secondary).font(.system(size: 12))
          }
          Spacer()
          Button("Switch workspace") { model.switchWorkspace() }.disabled(model.busy)
          Button("Sign out") { model.signOut() }.disabled(model.busy)
        }
      } else if model.signedIn {
        Text("Select a workspace").font(.system(size: 24, weight: .semibold))
        Text("Where would you like this Mac to appear?")
          .foregroundStyle(.secondary).font(.system(size: 14)).lineSpacing(3)
        if !model.email.isEmpty {
          Text(model.email)
            .font(.system(size: 12, weight: .medium))
            .foregroundStyle(.secondary)
            .lineLimit(1)
            .truncationMode(.middle)
        }
        HStack(spacing: 12) {
          Button {
            model.switchWorkspace()
          } label: {
            Label("Select workspace", systemImage: "building.2")
          }.buttonStyle(.borderedProminent).disabled(model.busy)
          Button("Sign out") { model.signOut() }
            .disabled(model.busy)
        }
      } else {
        Text(
          model.signingIn
            ? String(localized: "Finish signing in") : String(localized: "Connect your Mac to Okou")
        )
          .font(.system(size: 24, weight: .semibold))
        Text(model.signingIn
          ? String(localized: "Complete sign-in in the window that opened. We’ll continue automatically.")
          : String(localized: "Sign in to use this Mac from your phone or another computer."))
          .foregroundStyle(.secondary).font(.system(size: 14)).lineSpacing(3)
        Button {
          model.signIn()
        } label: {
          Label("Sign in", systemImage: "arrow.up.right.square")
        }.buttonStyle(.borderedProminent).disabled(model.busy)
      }
    }.padding(18).frame(maxWidth: .infinity, alignment: .leading).card()
  }
  private var permissionCard: some View {
    VStack(alignment: .leading, spacing: 12) {
      kicker(2, "Permissions", ready: model.permissionsReady)
      Text("Allow Okou to see and control your Mac").font(.system(size: 24, weight: .semibold))
      Text("This Mac will go online automatically. While online, Okou and people you grant desktop access can see and control it.")
        .foregroundStyle(.secondary)
      permissionRow(
        title: "Accessibility", subtitle: "Click, type, and interact with apps.",
        granted: model.permissions["accessibility"].bool == true, screen: false)
      permissionRow(
        title: "Screen Recording", subtitle: "See what’s on your screen.",
        granted: model.permissions["screenRecording"].bool == true, screen: true)
      Text("In Privacy & Security, turn on Okou for both permissions. If asked, quit and reopen Okou.")
        .font(.callout).foregroundStyle(.secondary)
    }.padding(18).frame(maxWidth: .infinity, alignment: .leading).card()
      .disabled(!model.signedIn || model.organization == nil || model.busy)
  }
  private func permissionRow(
    title: LocalizedStringKey, subtitle: LocalizedStringKey, granted: Bool, screen: Bool
  ) -> some View {
    HStack {
      VStack(alignment: .leading, spacing: 3) {
        Text(title).fontWeight(.semibold)
        Text(subtitle).font(.system(size: 12)).foregroundStyle(.secondary)
      }
      Spacer()
      Label(
        granted ? String(localized: "Enabled") : String(localized: "Not enabled"),
        systemImage: granted ? "checkmark" : "exclamationmark.circle"
      )
      .font(.system(size: 12, weight: .semibold)).padding(.horizontal, 9).padding(.vertical, 5)
      .foregroundStyle(granted ? Color.green : Color.orange)
      .background(granted ? Color.green.opacity(0.08) : Color.orange.opacity(0.08), in: Capsule())
      if !granted { Button("Enable") { model.requestPermission(screenRecording: screen) } }
      Button("Open System Settings") {
        model.openPermissionSettings(screen ? "ScreenCapture" : "Accessibility")
      }
    }.permissionRow()
  }
  private func hero(height: CGFloat) -> some View {
    VStack(spacing: 0) {
      VStack(spacing: 0) {
        if model.online {
          Radar().frame(width: 240, height: 240)
        } else {
          BrandImage(name: "symbol").frame(width: 108, height: 108)
            .background(
              Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 26)
            )
            .overlay {
              RoundedRectangle(cornerRadius: 26).stroke(Color(nsColor: .separatorColor), lineWidth: 1)
            }
            .opacity(0.62).padding(.bottom, 24)
        }
        Text(model.online ? model.deviceName : String(localized: "Offline"))
          .font(.system(size: 17, weight: .semibold))
          .padding(.top, model.online ? 24 : 0)
          .foregroundStyle(model.online ? Color.primary : Color.secondary)
        if model.online {
          HStack(spacing: 6) {
            Circle().fill(model.runtime.status == "online" ? Color.green : Color.orange).frame(
              width: 7, height: 7)
            Text(model.statusLabel)
          }
          .font(.system(size: 12.5)).foregroundStyle(.secondary)
          .padding(.top, 6)
          if model.runtime.status == "online" {
            openOkouButton.padding(.top, 24)
              .disabled(pendingProject.map { !$0.imported } ?? false)
            if let setup = pendingProject, let folder = setup.folder {
              projectStatus(setup, folder: folder)
                .id(model.runtime.hostId)
                .id(ObjectIdentifier(setup))
            } else if showConnectionGuide {
              Text("In a chat, type @ and select \(model.deviceName) to use this Mac.")
                .font(.system(size: 13)).foregroundStyle(.secondary)
                .multilineTextAlignment(.center).frame(maxWidth: 360).padding(.top, 12)
            }
          }
        } else {
          Button {
            model.goOnline()
          } label: {
            Label("Go online", systemImage: "play.fill")
          }
          .buttonStyle(.borderedProminent)
          .controlSize(.large)
          .padding(.top, 22)
          .disabled(model.busy || model.runtime.status == "disabled")
        }
      }.frame(maxWidth: .infinity, minHeight: height - 52)
      footerBar
    }
    .onChange(of: model.runtime.status, initial: true) { _, status in
      guard pendingProject == nil else {
        showConnectionGuide = false
        return
      }
      do { showConnectionGuide = try model.preferences.takeConnectionGuide(status: status) }
      catch { model.error = error.localizedDescription }
    }
  }
  private func projectStatus(_ setup: DesktopOnboarding, folder: URL) -> some View {
    VStack(spacing: 10) {
      if let error = setup.projectError {
        Text(error).foregroundStyle(.red)
        HStack {
          Button("Cancel import") { setup.selectFolder(nil) }
          if !setup.imported {
            Button("Try again") { importAttempt += 1 }
          }
        }
      } else if setup.imported {
        Text("Imported “\(folder.lastPathComponent)”. Open Okou to start a project chat.")
      } else {
        HStack {
          ProgressView().controlSize(.small)
          Text("Importing “\(folder.lastPathComponent)”…")
        }
      }
    }
    .font(.system(size: 13)).foregroundStyle(.secondary)
    .multilineTextAlignment(.center).frame(maxWidth: 360).padding(.top, 12)
    .task(id: importAttempt) { await setup.importProject() }
  }

  private var openOkouButton: some View {
    Button {
      if let setup = pendingProject {
        setup.openOkou()
      } else if NSWorkspace.shared.open(model.configuration.platformUrl) {
        showConnectionGuide = false
      } else {
        model.error = String(localized: "Couldn’t open Okou. Check your default browser and try again.")
      }
    } label: {
      HStack(spacing: 8) {
        Text("Open Okou")
        Image(systemName: "arrow.up.right").accessibilityHidden(true)
      }
      .font(.system(size: 14, weight: .medium))
      .padding(.horizontal, 16).frame(height: 36)
      .foregroundStyle(Color(nsColor: .textBackgroundColor))
      .background(
        Color(nsColor: .labelColor).opacity(hoveringOpenOkou ? 0.76 : 0.92),
        in: RoundedRectangle(cornerRadius: 8))
    }
    .buttonStyle(.plain)
    .onHover { hoveringOpenOkou = $0 }
    .help(model.configuration.platformUrl.absoluteString)
  }

  private func accessMenu(_ access: RemoteDeviceAccessState) -> some View {
    let label = access.accessLabel(at: model.accessNow)
    return Menu(label) {
      ForEach(access.serviceOptions, id: \.self) { option in
        Button(option.title(currentlyOpen: model.accessPhase.isOpen)) { model.setAccess(option) }
      }
    }
    .monospacedDigit()
    .fixedSize()
    .accessibilityLabel("Agent access")
    .accessibilityValue(label)
    .disabled(model.accessUpdating)
  }

  @ViewBuilder private var accessError: some View {
    if let message = model.accessError {
      Text(message).font(.system(size: 11.5))
        .foregroundStyle(.red).lineLimit(2)
    }
  }

  private var footerBar: some View {
    HStack {
      if !model.online {
        Circle().fill(model.permissionsReady ? Color.green : Color.orange).frame(width: 7, height: 7)
      }
      Text(model.email + (model.organization.map { " · " + $0 } ?? "")).font(.system(size: 12))
        .foregroundStyle(.secondary).lineLimit(1)
      Spacer()
    }.frame(height: 52).overlay(alignment: .top) {
      Divider()
    }
  }
  private var logsView: some View {
    let allEntries = model.logEntries
    let threadSummaries = CommandLogEntry.threadSummaries(from: allEntries)
    let effectiveFilter: LogsThreadFilter = {
      switch selectedThreadFilter {
      case .all:
        return .all
      case .thread, .unassigned:
        return threadSummaries.contains(where: { $0.filter == selectedThreadFilter })
          ? selectedThreadFilter : .all
      }
    }()
    let filteredEntries = CommandLogEntry.filtered(
      allEntries, thread: effectiveFilter, query: logSearchQuery)
    let selectedEntry = selectedLogId.flatMap { id in
      filteredEntries.first { $0.id == id }
    }
    let hasThreadedEntries = allEntries.contains { $0.threadId != nil }
    let showThreadColumn = effectiveFilter == .all && hasThreadedEntries
    let runningCount = filteredEntries.filter { $0.status == .running }.count

    return Group {
      if allEntries.isEmpty {
        VStack(spacing: 10) {
          Image(systemName: "text.alignleft")
            .font(.system(size: 26))
            .foregroundStyle(.tertiary)
          Text("No commands yet")
            .font(.system(size: 15, weight: .medium))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
      } else {
        GeometryReader { geometry in
          let dividerThickness = 1 / displayScale
          let containerWidth = Double(geometry.size.width)
          let sidebarWidth = CGFloat(
            LogsLayout.clampedSidebarWidth(
              Double(logsSidebarDragWidth ?? model.logsSidebarWidth),
              containerWidth: containerWidth))
          let mainWidth = max(0, geometry.size.width - sidebarWidth - dividerThickness)

          ZStack(alignment: .leading) {
            HStack(spacing: 0) {
              logsThreadSidebar(
                totalCount: allEntries.count,
                summaries: threadSummaries,
                activeFilter: effectiveFilter
              )
              .frame(width: sidebarWidth)
              .background(Color(nsColor: .windowBackgroundColor))

              Rectangle()
                .fill(
                  (isHoveringLogsSidebarDivider || logsSidebarDragStartWidth != nil)
                    ? Color.primary.opacity(0.22)
                    : Color(nsColor: .separatorColor)
                )
                .frame(width: dividerThickness)

              logsMainPane(
                entries: filteredEntries,
                selectedEntry: selectedEntry,
                showThreadColumn: showThreadColumn,
                showDirectoryColumn: mainWidth >= 680,
                runningCount: runningCount,
                dividerThickness: dividerThickness
              )
            }
            .background(Color(nsColor: .controlBackgroundColor))

            LogsSplitResizeHandle(
              axis: .horizontal,
              onDragStart: {
                logsSidebarDragStartWidth = sidebarWidth
                logsSidebarDragWidth = sidebarWidth
              },
              onDragChanged: { delta in
                let start = logsSidebarDragStartWidth ?? sidebarWidth
                logsSidebarDragWidth = CGFloat(
                  LogsLayout.clampedSidebarWidth(
                    Double(start + delta),
                    containerWidth: containerWidth))
              },
              onDragEnded: { delta in
                let start = logsSidebarDragStartWidth ?? sidebarWidth
                let finalWidth = CGFloat(
                  LogsLayout.clampedSidebarWidth(
                    Double(start + delta),
                    containerWidth: containerWidth))
                logsSidebarDragStartWidth = nil
                logsSidebarDragWidth = nil
                model.setLogsSidebarWidth(finalWidth)
              },
              onDragCancelled: {
                logsSidebarDragStartWidth = nil
                logsSidebarDragWidth = nil
              },
              onDoubleClick: {
                logsSidebarDragStartWidth = nil
                logsSidebarDragWidth = nil
                model.setLogsSidebarWidth(CGFloat(LogsLayout.defaultSidebarWidth))
              },
              onHoverChanged: { hovering in
                isHoveringLogsSidebarDivider = hovering
              }
            )
            .frame(width: 9, height: geometry.size.height)
            .padding(.leading, max(0, sidebarWidth + dividerThickness / 2 - 4.5))
          }
          .onDisappear {
            logsSidebarDragStartWidth = nil
            logsSidebarDragWidth = nil
            isHoveringLogsSidebarDivider = false
            logsDetailDragStartHeight = nil
            logsDetailDragHeight = nil
            isHoveringLogsDetailDivider = false
          }
        }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
  }

  private func logsThreadSidebar(
    totalCount: Int,
    summaries: [LogsThreadSummary],
    activeFilter: LogsThreadFilter
  ) -> some View {
    ScrollView {
      LazyVStack(alignment: .leading, spacing: 2) {
        threadSidebarRow(
          filter: .all,
          title: "All threads",
          count: totalCount,
          runningCount: 0,
          failedCount: 0,
          isAll: true,
          selected: activeFilter == .all)

        if !summaries.isEmpty {
          Divider()
            .padding(.horizontal, 8)
            .padding(.vertical, 6)

          ForEach(summaries) { summary in
            threadSidebarRow(
              filter: summary.filter,
              title: summary.title,
              count: summary.count,
              runningCount: summary.runningCount,
              failedCount: summary.failedCount,
              isAll: false,
              selected: activeFilter == summary.filter)
          }
        }
      }
      .padding(8)
    }
  }

  private func threadSidebarRow(
    filter: LogsThreadFilter,
    title: String,
    count: Int,
    runningCount: Int,
    failedCount: Int,
    isAll: Bool,
    selected: Bool
  ) -> some View {
    Button {
      selectedThreadFilter = filter
      selectedLogId = nil
    } label: {
      HStack(spacing: 8) {
        ZStack {
          if isAll {
            Image(systemName: "line.3.horizontal.decrease")
              .font(.system(size: 11, weight: .medium))
              .foregroundStyle(.secondary)
          } else if runningCount > 0 {
            Circle().fill(.orange).frame(width: 7, height: 7)
          } else if failedCount > 0 {
            Circle().fill(.red).frame(width: 7, height: 7)
          } else {
            Text("#")
              .font(.system(size: 11.5, weight: .semibold))
              .foregroundStyle(.secondary)
          }
        }
        .frame(width: 14, height: 14)

        Text(title)
          .font(.system(size: 12.5, weight: selected ? .semibold : .regular))
          .lineLimit(1)
          .truncationMode(.tail)
          .frame(maxWidth: .infinity, alignment: .leading)

        Text("\(count)")
          .font(.system(size: 11))
          .monospacedDigit()
          .foregroundStyle(.secondary)
      }
      .padding(.horizontal, 9)
      .padding(.vertical, 7)
      .contentShape(Rectangle())
      .background(
        selected
          ? Color.accentColor.opacity(0.16)
          : hoveredThreadFilter == filter ? Color.primary.opacity(0.07) : .clear,
        in: RoundedRectangle(cornerRadius: 7))
    }
    .buttonStyle(.plain)
    .onHover { hoveredThreadFilter = $0 ? filter : nil }
  }

  private func logsMainPane(
    entries: [CommandLogEntry],
    selectedEntry: CommandLogEntry?,
    showThreadColumn: Bool,
    showDirectoryColumn: Bool,
    runningCount: Int,
    dividerThickness: CGFloat
  ) -> some View {
    GeometryReader { paneGeometry in
      let totalHeight = Double(paneGeometry.size.height)
      let detailHeight = CGFloat(
        LogsLayout.clampedDetailHeight(
          Double(logsDetailDragHeight ?? model.logsDetailHeight),
          containerHeight: totalHeight))

      ZStack(alignment: .bottom) {
        VStack(spacing: 0) {
          logsToolbar(
            count: entries.count,
            runningCount: runningCount,
            dividerThickness: dividerThickness)

          logsTableHeader(
            showThreadColumn: showThreadColumn,
            showDirectoryColumn: showDirectoryColumn)

          if entries.isEmpty {
            VStack(spacing: 8) {
              Text("No matching commands")
                .font(.system(size: 13.5, weight: .medium))
                .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
          } else {
            ScrollView {
              LazyVStack(spacing: 0) {
                ForEach(Array(entries.enumerated()), id: \.element.id) { index, entry in
                  logTableRow(
                    entry,
                    isEven: index % 2 == 1,
                    selected: entry.id == selectedEntry?.id,
                    showThreadColumn: showThreadColumn,
                    showDirectoryColumn: showDirectoryColumn,
                    dividerThickness: dividerThickness)
                }
              }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
          }

          if let selectedEntry {
            Rectangle()
              .fill(
                (isHoveringLogsDetailDivider || logsDetailDragStartHeight != nil)
                  ? Color.primary.opacity(0.24)
                  : Color(nsColor: .separatorColor)
              )
              .frame(height: dividerThickness)

            logDetailDrawer(selectedEntry, dividerThickness: dividerThickness)
              .frame(height: detailHeight)
          }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)

        if selectedEntry != nil {
          LogsSplitResizeHandle(
            axis: .vertical,
            onDragStart: {
              logsDetailDragStartHeight = detailHeight
              logsDetailDragHeight = detailHeight
            },
            onDragChanged: { delta in
              let start = logsDetailDragStartHeight ?? detailHeight
              logsDetailDragHeight = CGFloat(
                LogsLayout.clampedDetailHeight(
                  Double(start + delta),
                  containerHeight: totalHeight))
            },
            onDragEnded: { delta in
              let start = logsDetailDragStartHeight ?? detailHeight
              let finalHeight = CGFloat(
                LogsLayout.clampedDetailHeight(
                  Double(start + delta),
                  containerHeight: totalHeight))
              logsDetailDragStartHeight = nil
              logsDetailDragHeight = nil
              model.setLogsDetailHeight(finalHeight)
            },
            onDragCancelled: {
              logsDetailDragStartHeight = nil
              logsDetailDragHeight = nil
            },
            onDoubleClick: {
              logsDetailDragStartHeight = nil
              logsDetailDragHeight = nil
              model.setLogsDetailHeight(CGFloat(LogsLayout.defaultDetailHeight))
            },
            onHoverChanged: { hovering in
              isHoveringLogsDetailDivider = hovering
            }
          )
          .frame(width: paneGeometry.size.width, height: 9)
          .padding(.bottom, max(0, detailHeight - 4.5))

          Button("") {
            selectedLogId = nil
          }
          .keyboardShortcut(.escape, modifiers: [])
          .frame(width: 0, height: 0)
          .opacity(0)
          .accessibilityHidden(true)
        }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
  }

  private func logsToolbar(
    count: Int,
    runningCount: Int,
    dividerThickness: CGFloat
  ) -> some View {
    HStack(spacing: 10) {
      HStack(spacing: 6) {
        Image(systemName: "magnifyingglass")
          .font(.system(size: 11.5))
          .foregroundStyle(.secondary)
        TextField("Filter commands", text: $logSearchQuery)
          .textFieldStyle(.plain)
          .font(.system(size: 12.5))
        if !logSearchQuery.isEmpty {
          Button {
            logSearchQuery = ""
          } label: {
            Image(systemName: "xmark.circle.fill")
              .font(.system(size: 12))
              .foregroundStyle(.secondary)
          }
          .buttonStyle(.plain)
        }
      }
      .padding(.horizontal, 9)
      .frame(width: 240, height: 26)
      .background(Color(nsColor: .textBackgroundColor), in: RoundedRectangle(cornerRadius: 7))
      .overlay {
        RoundedRectangle(cornerRadius: 7)
          .stroke(Color(nsColor: .separatorColor), lineWidth: dividerThickness)
      }

      Spacer()

      if runningCount > 0 {
        HStack(spacing: 5) {
          Circle().fill(.orange).frame(width: 6, height: 6)
          Text("\(runningCount) running")
            .font(.system(size: 11.5, weight: .medium))
        }
      }

      Text("\(count) \(count == 1 ? "command" : "commands")")
        .font(.system(size: 11.5))
        .monospacedDigit()
        .foregroundStyle(.secondary)

      Button("Clear") {
        selectedLogId = nil
        model.clearLogEntries()
      }
      .buttonStyle(.bordered)
    }
    .padding(.horizontal, 14)
    .frame(height: 40)
    .background(Color(nsColor: .windowBackgroundColor))
    .overlay(alignment: .bottom) {
      Divider()
    }
  }

  private func logsTableHeader(
    showThreadColumn: Bool,
    showDirectoryColumn: Bool
  ) -> some View {
    HStack(spacing: 10) {
      Color.clear.frame(width: 14)
      Text("Time").frame(width: 78, alignment: .leading)
      if showThreadColumn {
        Text("Thread").frame(width: 152, alignment: .leading)
      }
      Text("Type").frame(width: 74, alignment: .leading)
      Text("Command").frame(maxWidth: .infinity, alignment: .leading)
      if showDirectoryColumn {
        Text("Directory").frame(width: 148, alignment: .leading)
      }
      Text("Duration").frame(width: 66, alignment: .trailing)
    }
    .font(.system(size: 11.5, weight: .medium))
    .foregroundStyle(.secondary)
    .padding(.horizontal, 14)
    .frame(height: 30)
    .background(Color(nsColor: .windowBackgroundColor))
    .overlay(alignment: .bottom) {
      Divider()
    }
  }

  private func logTableRow(
    _ entry: CommandLogEntry,
    isEven: Bool,
    selected: Bool,
    showThreadColumn: Bool,
    showDirectoryColumn: Bool,
    dividerThickness: CGFloat
  ) -> some View {
    Button {
      if selected {
        selectedLogId = nil
      } else {
        selectedLogId = entry.id
        selectedDetailTab = defaultDetailTab(for: entry)
      }
      copiedLogId = nil
      copiedCommandLogId = nil
    } label: {
      HStack(spacing: 10) {
        logStatusIndicator(entry.status)
          .frame(width: 14)

        Text(entry.startedAt.formatted(date: .omitted, time: .standard))
          .font(.system(size: 11.5, design: .monospaced))
          .monospacedDigit()
          .foregroundStyle(.secondary)
          .lineLimit(1)
          .frame(width: 78, alignment: .leading)

        if showThreadColumn {
          Group {
            if let threadLabel = entry.displayThreadLabel {
              Text(threadLabel)
                .font(.system(size: 11.5))
                .lineLimit(1)
                .truncationMode(.tail)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(
                  Color.primary.opacity(0.05),
                  in: RoundedRectangle(cornerRadius: 5)
                )
                .overlay {
                  RoundedRectangle(cornerRadius: 5)
                    .stroke(Color(nsColor: .separatorColor), lineWidth: dividerThickness)
                }
            } else {
              Text("—")
                .font(.system(size: 11.5))
                .foregroundStyle(.secondary)
            }
          }
          .frame(width: 152, alignment: .leading)
        }

        logKindBadge(entry.entryKind)
          .frame(width: 74, alignment: .leading)

        Text(entry.compactTitle)
          .font(
            .system(
              size: entry.isMonospaceTitle ? 12 : 12.5, weight: .medium,
              design: entry.isMonospaceTitle ? .monospaced : .default)
          )
          .lineLimit(1)
          .truncationMode(.tail)
          .frame(maxWidth: .infinity, alignment: .leading)

        if showDirectoryColumn {
          Text(entry.displayLocation ?? "—")
            .font(.system(size: 11.5, design: .monospaced))
            .foregroundStyle(.secondary)
            .lineLimit(1)
            .truncationMode(.middle)
            .frame(width: 148, alignment: .leading)
        }

        Text(entry.durationText() ?? (entry.status == .running ? "…" : "—"))
          .font(.system(size: 11.5, design: .monospaced))
          .monospacedDigit()
          .foregroundStyle(.secondary)
          .lineLimit(1)
          .frame(width: 66, alignment: .trailing)
      }
      .padding(.horizontal, 14)
      .frame(height: 34)
      .contentShape(Rectangle())
      .background(
        selected
          ? Color.accentColor.opacity(0.16)
          : hoveredLogId == entry.id
            ? Color.primary.opacity(0.08)
            : isEven ? Color.primary.opacity(0.035) : .clear
      )
      .overlay(alignment: .bottom) {
        Rectangle()
          .fill(Color(nsColor: .separatorColor))
          .frame(height: dividerThickness)
      }
    }
    .buttonStyle(.plain)
    .onHover { hoveredLogId = $0 ? entry.id : nil }
  }

  private func defaultDetailTab(for entry: CommandLogEntry) -> LogDetailTab {
    switch entry.content {
    case .output:
      return .output
    case .details:
      return .details
    }
  }

  private func logKindBadge(_ kind: CommandLogEntry.EntryKind) -> some View {
    let color: Color = switch kind {
    case .exec: .indigo
    case .shell: .green
    case .upload: .orange
    case .download: .blue
    case .pipe: .purple
    case .desktop: .secondary
    }
    return Text(kind.label)
      .font(.system(size: 11, weight: .medium))
      .padding(.horizontal, 7)
      .frame(height: 19)
      .background(color.opacity(0.16), in: RoundedRectangle(cornerRadius: 5))
  }

  private func logStatusIndicator(_ status: CommandLogEntry.Status) -> some View {
    ZStack {
      switch status {
      case .running:
        ProgressView().controlSize(.mini).scaleEffect(0.65)
      case .succeeded:
        Circle().fill(Color.green).frame(width: 7, height: 7)
      case .failed:
        Circle().fill(.red).frame(width: 7, height: 7)
      }
    }
    .frame(width: 11, height: 11)
  }

  private func logDetailDrawer(_ entry: CommandLogEntry, dividerThickness: CGFloat) -> some View {
    let availableTabs = detailTabs(for: entry)
    let activeTab = availableTabs.contains(selectedDetailTab)
      ? selectedDetailTab : defaultDetailTab(for: entry)

    return VStack(spacing: 0) {
      Capsule()
        .fill(Color.primary.opacity(0.14))
        .frame(width: 32, height: 3)
        .padding(.top, 5)
        .padding(.bottom, 4)

      HStack(spacing: 10) {
        HStack(spacing: 8) {
          logStatusIndicator(entry.status)
          Text(entry.compactTitle)
            .font(
              .system(
                size: entry.isMonospaceTitle ? 12.5 : 13.5, weight: .semibold,
                design: entry.isMonospaceTitle ? .monospaced : .default)
            )
            .textSelection(.enabled)
            .lineLimit(1)
            .truncationMode(.tail)
          logKindBadge(entry.entryKind)
          HStack(spacing: 5) {
            Text(statusText(for: entry.status))
              .fontWeight(.medium)
              .foregroundStyle(.primary)
            Text("·")
            Text(entry.startedAt.formatted(date: .omitted, time: .standard))
              .monospacedDigit()
            if let duration = entry.durationText() {
              Text("·")
              Text(duration).monospacedDigit()
            }
            if let location = entry.displayLocation {
              Text("·")
              Text(location)
                .font(.system(size: 11.5, design: .monospaced))
                .lineLimit(1)
                .truncationMode(.middle)
            }
          }
          .font(.system(size: 12))
          .foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)

        HStack(spacing: 6) {
          if entry.status == .running, let pid = entry.stoppablePID {
            Button("Stop", role: .destructive) { model.stopRemoteProcess(pid: pid) }
              .buttonStyle(.bordered)
          }
          if let threadId = entry.threadId {
            Button("Open thread") { model.openThread(id: threadId) }
              .buttonStyle(.bordered)
          }
          Button(copiedLogId == entry.id ? "Copied" : "Copy") {
            copyLogEntry(entry)
          }
          .buttonStyle(.bordered)

          Button {
            selectedLogId = nil
          } label: {
            Image(systemName: "chevron.down")
              .font(.system(size: 11, weight: .semibold))
              .foregroundStyle(.secondary)
              .frame(width: 26, height: 26)
              .background(
                hoveredCollapseDetail
                  ? Color.primary.opacity(0.08) : .clear,
                in: RoundedRectangle(cornerRadius: 6))
          }
          .buttonStyle(.plain)
          .onHover { hoveredCollapseDetail = $0 }
          .accessibilityLabel("Close detail panel")
        }
      }
      .padding(.horizontal, 16)
      .padding(.bottom, 8)

      HStack(spacing: 4) {
        Picker("Log detail", selection: Binding(
          get: { activeTab }, set: { selectedDetailTab = $0 }
        )) {
          ForEach(availableTabs, id: \.self) { tab in
            Text(tab.label).tag(tab)
          }
        }
        .pickerStyle(.segmented)
        .labelsHidden()
        .fixedSize()
        Spacer()
        if let threadLabel = entry.displayThreadLabel {
          Text(threadLabel)
            .font(.system(size: 11.5))
            .foregroundStyle(.secondary)
            .lineLimit(1)
            .truncationMode(.tail)
        }
      }
      .padding(.horizontal, 16)
      .padding(.bottom, 8)
      .overlay(alignment: .bottom) {
        Divider()
      }

      ScrollView {
        VStack(alignment: .leading, spacing: 10) {
          switch activeTab {
          case .output:
            if case .output(let text, let errorText, let truncatedPath) = entry.content {
              logOutputBlock(text: text, errorText: errorText, running: entry.status == .running)
              if let truncatedPath {
                HStack {
                  Text("Output truncated")
                    .font(.system(size: 12))
                    .foregroundStyle(.secondary)
                  Spacer()
                  Button("Reveal in Finder") {
                    model.revealLogFile(at: truncatedPath)
                  }
                  .buttonStyle(.link)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(
                  Color(nsColor: .windowBackgroundColor),
                  in: RoundedRectangle(cornerRadius: 8)
                )
                .overlay {
                  RoundedRectangle(cornerRadius: 8)
                    .stroke(Color(nsColor: .separatorColor), lineWidth: dividerThickness)
                }
              }
            }

          case .command:
            if let commandText = entry.displayCommand {
              VStack(alignment: .leading, spacing: 8) {
                HStack {
                  Spacer()
                  Button(copiedCommandLogId == entry.id ? "Copied" : "Copy command") {
                    copyCommandText(entry, commandText: commandText)
                  }
                  .buttonStyle(.bordered)
                }
                Text(commandText)
                  .font(.system(size: 12, design: .monospaced))
                  .lineSpacing(3)
                  .textSelection(.enabled)
                  .frame(maxWidth: .infinity, alignment: .leading)
                  .padding(12)
                  .background(
                    Color.primary.opacity(0.05),
                    in: RoundedRectangle(cornerRadius: 8)
                  )
                  .overlay {
                    RoundedRectangle(cornerRadius: 8)
                      .stroke(Color(nsColor: .separatorColor), lineWidth: dividerThickness)
                  }
              }
            }

          case .details:
            logDetailsCard(entry, dividerThickness: dividerThickness)
          }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
      }
    }
    .background(Color(nsColor: .controlBackgroundColor))
  }

  private func detailTabs(for entry: CommandLogEntry) -> [LogDetailTab] {
    var tabs: [LogDetailTab] = []
    if case .output = entry.content {
      tabs.append(.output)
    }
    if let commandText = entry.displayCommand, !commandText.isEmpty {
      tabs.append(.command)
    }
    tabs.append(.details)
    return tabs
  }

  private func logDetailsCard(_ entry: CommandLogEntry, dividerThickness: CGFloat) -> some View {
    var rows: [CommandLogDetailRow] = []
    if let threadLabel = entry.displayThreadLabel {
      rows.append(CommandLogDetailRow(id: "meta:thread", label: "Thread", value: threadLabel))
    }
    rows.append(CommandLogDetailRow(id: "meta:type", label: "Type", value: entry.entryKind.label))
    rows.append(
      CommandLogDetailRow(id: "meta:status", label: "Status", value: statusText(for: entry.status)))
    if let exitCode = entry.exitCode {
      rows.append(
        CommandLogDetailRow(id: "meta:exit", label: "Exit code", value: "\(exitCode)"))
    }
    if let location = entry.displayLocation {
      rows.append(CommandLogDetailRow(id: "meta:location", label: "Directory", value: location))
    }
    if let duration = entry.durationText() {
      rows.append(CommandLogDetailRow(id: "meta:duration", label: "Duration", value: duration))
    }
    if case .details(let extraRows) = entry.content {
      rows.append(contentsOf: extraRows)
    }

    return VStack(spacing: 0) {
      ForEach(Array(rows.enumerated()), id: \.offset) { index, row in
        if index > 0 {
          Divider()
        }
        HStack(spacing: 12) {
          Text(row.label)
            .font(.system(size: 12.5))
            .foregroundStyle(row.value.isEmpty ? Color.primary : Color.secondary)
            .textSelection(.enabled)
          Spacer()
          if !row.value.isEmpty {
            Text(row.value)
              .font(.system(size: 12, design: .monospaced))
              .textSelection(.enabled)
          }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
      }
    }
    .background(Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 9))
    .overlay {
      RoundedRectangle(cornerRadius: 9)
        .stroke(Color(nsColor: .separatorColor), lineWidth: dividerThickness)
    }
  }
  private func copyCommandText(_ entry: CommandLogEntry, commandText: String) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(commandText, forType: .string)
    copiedCommandLogId = entry.id
    let entryId = entry.id
    Task { @MainActor in
      try? await Task.sleep(for: .seconds(1.2))
      if copiedCommandLogId == entryId { copiedCommandLogId = nil }
    }
  }
  private func logOutputBlock(text: String, errorText: String?, running: Bool) -> some View {
    let hasStdout = !text.isEmpty
    let hasStderr = !(errorText ?? "").isEmpty
    return VStack(alignment: .leading, spacing: 8) {
      if !hasStdout && !hasStderr {
        Text(running ? "Waiting for output..." : "No output")
          .font(.system(size: 12, design: .monospaced))
          .foregroundStyle(.secondary)
      } else {
        if hasStdout {
          Text(text)
            .font(.system(size: 12, design: .monospaced))
            .lineSpacing(3)
        }
        if let errorText, hasStderr {
          Text(errorText)
            .font(.system(size: 12, design: .monospaced))
            .foregroundStyle(.red)
            .lineSpacing(3)
        }
      }
    }
    .textSelection(.enabled)
    .frame(maxWidth: .infinity, minHeight: 160, alignment: .topLeading)
    .padding(16)
    .background(
      Color(nsColor: .textBackgroundColor),
      in: RoundedRectangle(cornerRadius: 10))
  }
  private func statusText(for status: CommandLogEntry.Status) -> String {
    switch status {
    case .running: return "Running"
    case .succeeded: return "Succeeded"
    case .failed: return "Failed"
    }
  }
  private func copyLogEntry(_ entry: CommandLogEntry) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(entry.copyableText, forType: .string)
    copiedLogId = entry.id
    let entryId = entry.id
    Task { @MainActor in
      try? await Task.sleep(for: .seconds(1.2))
      if copiedLogId == entryId { copiedLogId = nil }
    }
  }
  private var settingsView: some View {
    Form {
      Section("General") {
        Toggle(
          "Keep this Mac awake",
          isOn: Binding(get: { model.keepAwake }, set: { model.setKeepAwake($0) })
        ).toggleStyle(.switch)
        LabeledContent(model.statusLabel) {
          if model.online {
            Button("Go offline") { model.goOffline() }.disabled(model.busy)
          } else {
            Button("Go online") { model.goOnline() }
              .disabled(model.busy || model.runtime.status == "disabled")
          }
        }
      }
      Section {
        if let access = model.accessState, !access.services.isEmpty {
          LabeledContent("Agent access") { accessMenu(access) }
          accessError
        }
        settingsPermissionRow(
          "Accessibility", granted: model.permissions["accessibility"].bool == true, screen: false)
        settingsPermissionRow(
          "Screen Recording", granted: model.permissions["screenRecording"].bool == true,
          screen: true)
        if model.localCodingAgentsAvailable,
          let hooks = model.localAgentHooks,
          hooks.hasDetectedTools
        {
          codingAgentsPermissionRow(hooks)
        }
      } header: {
        Text("Permissions")
      } footer: {
        settingsFootnote("With both permissions, you and people with desktop access can view and control this Mac while it’s online.")
      }
      if model.chromeAvailable {
        ChromeSettingsSection(model: model)
      }
      if model.antigravityAvailable {
        Section {
          LabeledContent("Antigravity") {
            HStack(spacing: 8) {
              if model.subscriptionSyncing {
                ProgressView().controlSize(.small)
              }
              Button(model.subscriptionSyncing ? "Syncing..." : "Sync Subscription") {
                model.syncAntigravitySubscription()
              }
              .disabled(model.subscriptionSyncing || model.busy)
            }
          }
          if let message = model.subscriptionSyncMessage {
            Label {
              Text(message)
            } icon: {
              Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            }
            .font(.caption)
          }
          if let error = model.subscriptionSyncError {
            Text(error)
              .font(.caption)
              .foregroundStyle(.red)
          }
        } header: {
          Text("Subscriptions")
        } footer: {
          settingsFootnote("Scan your local agy login on this Mac and sync it to your Okou Antigravity subscriptions.")
        }
      }
      Section("Account") {
        LabeledContent("Email", value: model.email)
        LabeledContent("Workspace") {
          HStack {
            Text(model.organization ?? "")
            Button("Switch workspace") { model.switchWorkspace() }.disabled(model.busy)
          }
        }
        HStack {
          Spacer()
          Button("Sign out", role: .destructive) { model.signOut() }.disabled(model.busy)
        }
      }
      Section("About") {
        LabeledContent("Version") {
          HStack {
            Text(model.version)
            Button("Check for Updates...") { model.checkForUpdates?() }
              .disabled(!model.canCheckForUpdates)
          }
        }
      }
    }
    .formStyle(.grouped)
  }
  private func settingsFootnote(_ text: String) -> some View {
    Text(text)
      .font(.subheadline)
      .foregroundStyle(.secondary)
      .multilineTextAlignment(.leading)
      .frame(maxWidth: .infinity, alignment: .leading)
  }
  private func settingsPermissionRow(_ title: String, granted: Bool, screen: Bool) -> some View {
    LabeledContent(title) {
      if granted {
        Label {
          Text("Granted")
        } icon: {
          Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
        }
      } else {
        HStack {
          Button("Enable") { model.requestPermission(screenRecording: screen) }
          Button("Open System Settings") {
            model.openPermissionSettings(screen ? "ScreenCapture" : "Accessibility")
          }
        }
      }
    }
  }
  @ViewBuilder
  private func codingAgentsPermissionRow(_ hooks: LocalAgentHooksHealth) -> some View {
    VStack(alignment: .leading, spacing: 6) {
      LabeledContent {
        if model.localAgentHooksBusy {
          ProgressView().controlSize(.small)
        } else if hooks.allReady {
          HStack(spacing: 8) {
            Label {
              Text("Enabled")
            } icon: {
              Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
            }
            Menu {
              Button("Re-check") { model.refreshLocalAgentHooks() }
              Divider()
              Button("Disable", role: .destructive) { model.disableLocalAgentHooks() }
            } label: {
              Image(systemName: "ellipsis.circle")
                .foregroundStyle(.secondary)
            }
            .menuStyle(.borderlessButton)
            .menuIndicator(.hidden)
            .fixedSize()
            .accessibilityLabel(String(localized: "Manage Coding Agents"))
          }
        } else {
          HStack(spacing: 8) {
            Button(hooks.needsUpdate ? String(localized: "Update") : String(localized: "Enable")) {
              model.enableLocalAgentHooks()
            }
            if hooks.anyReady {
              Button("Disable", role: .destructive) {
                model.disableLocalAgentHooks()
              }
            }
          }
        }
      } label: {
        VStack(alignment: .leading, spacing: 2) {
          Text("Coding Agents")
          Text(codingAgentsSubtitle(hooks))
            .font(.system(size: 11.5))
            .foregroundStyle(.secondary)
        }
      }
      if let notice = model.localAgentHooksNotice {
        Text(notice)
          .font(.system(size: 11.5))
          .foregroundStyle(.secondary)
      }
      if let error = model.localAgentHooksError {
        Text(error)
          .font(.system(size: 11.5))
          .foregroundStyle(.red)
          .lineLimit(2)
      }
    }
  }
  private func codingAgentsSubtitle(_ hooks: LocalAgentHooksHealth) -> String {
    let tools = hooks.detectedNames.joined(separator: ", ")
    if hooks.allReady {
      return String(
        format: String(localized: "%@ · Live status and approvals in Okou."),
        tools)
    }
    if hooks.needsUpdate {
      let pending = hooks.pendingNames.joined(separator: ", ")
      return String(
        format: String(localized: "Update %@ to sync status and approve requests from Okou."),
        pending)
    }
    return String(
      format: String(localized: "Sync %@ status and approve permission requests from Okou."),
      tools)
  }
  private var diagnostics: some View {
    VStack(alignment: .leading, spacing: 16) {
      HStack {
        Text("Error details").font(.title2.bold())
        Spacer()
        Button("Close") { model.showDiagnostics = false }
      }
      ScrollView {
        VStack(alignment: .leading, spacing: 14) {
          Text("Local Computer Use runtime diagnostics").foregroundStyle(.secondary)
          Text(
            "Status: \(model.statusLabel)\nHost ID: \(model.runtime.hostId ?? "Not registered")"
          )
          Text("Latest error").fontWeight(.semibold)
          Text(model.error ?? model.runtime.lastError ?? "No errors captured.")
          Text("Recent error log").fontWeight(.semibold)
          ForEach(Array(model.runtime.errors.enumerated()), id: \.offset) { _, error in
            Text(error).font(.system(size: 12, design: .monospaced))
          }
        }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
      }
    }.padding(24).frame(width: 640, height: 420)
  }
  private func kicker(_ number: Int, _ label: LocalizedStringKey, ready: Bool) -> some View {
    HStack(spacing: 9) {
      Image(systemName: ready ? "checkmark.circle.fill" : "\(number).circle.fill")
        .font(.system(size: 22))
        .foregroundStyle(ready ? Color.green : Color.accentColor)
      Text(label).font(.system(size: 12, weight: .semibold)).foregroundStyle(.secondary)
    }
  }
}

private struct ChromeSettingsSection: View {
  @ObservedObject var model: DesktopModel
  @State private var panel: ChromeSetupPanel?

  private static let chromeIcon = NSWorkspace.shared.urlForApplication(
    withBundleIdentifier: "com.google.Chrome"
  ).map { NSWorkspace.shared.icon(forFile: $0.path) }

  private var canConnect: Bool { model.runtime.status == "online" }
  private var hasProfiles: Bool { canConnect && !model.chromeProfiles.isEmpty }

  var body: some View {
    Section {
      if hasProfiles {
        ForEach(model.chromeProfiles) { profile in
          ChromeProfileRow(profile: profile, model: model)
        }
        if model.chromeProfiles.filter({ $0.active > 0 }).count > 1 {
          Button("Stop all Chrome tasks") {
            for profile in model.chromeProfiles { model.manageChrome(profile) }
          }
        }
      } else {
        HStack(spacing: 10) {
          if let icon = Self.chromeIcon {
            Image(nsImage: icon).resizable().frame(width: 32, height: 32)
          } else {
            Image(systemName: "puzzlepiece.extension").font(.title)
          }
          VStack(alignment: .leading, spacing: 2) {
            Text("Okou extension")
            if !canConnect {
              Text(model.online ? model.statusLabel : "Go online to connect Chrome.")
                .font(.caption).foregroundStyle(.secondary)
            }
          }
          Spacer()
          if canConnect {
            Button("Install…", action: openGuide)
          } else if !model.online {
            Button("Go online") { model.goOnline() }
              .disabled(model.busy || model.runtime.status == "disabled")
          }
        }
      }
      if canConnect, let notice = model.chromeNotice {
        Text(notice).font(.subheadline).foregroundStyle(.secondary)
      }
    } header: {
      HStack {
        Text("Chrome")
        if hasProfiles {
          Spacer()
          Button("Add profile…", action: openGuide).buttonStyle(.link)
        }
      }
    }
    .onChange(of: model.chromeProfiles) { _, profiles in panel?.update(profiles: profiles) }
    .onChange(of: canConnect) { _, online in
      if !online { closeGuide() }
    }
    .onDisappear { closeGuide() }
  }

  private func openGuide() {
    if let panel, panel.isVisible {
      panel.present()
      return
    }
    let guide = ChromeSetupPanel(profiles: model.chromeProfiles, revealFolder: model.revealChromeExtension)
    panel = guide
    guide.present()
  }

  private func closeGuide() {
    panel?.close()
    panel = nil
  }
}

private struct ChromeProfileRow: View {
  let profile: ChromeProfile
  @ObservedObject var model: DesktopModel
  @State private var draft: String?
  @FocusState private var nameFocused: Bool

  private func saveName() {
    guard let draft else { return }
    model.manageChrome(profile, name: draft)
    self.draft = nil
  }

  private var profileName: some View {
    HStack(spacing: 6) {
      if draft != nil {
        TextField("Profile name", text: Binding(
          get: { draft ?? profile.name }, set: { draft = String($0.prefix(40)) }
        ))
        .labelsHidden()
        .textFieldStyle(.roundedBorder)
        .frame(maxWidth: 220)
        .focused($nameFocused)
        .onAppear { nameFocused = true }
        .onSubmit(saveName)
        .onExitCommand { draft = nil }
        Button("Cancel") { draft = nil }
        Button("Save", action: saveName).buttonStyle(.borderedProminent)
      } else {
        Text(profile.name).fontWeight(.medium).lineLimit(1).help(profile.name)
        Button("Rename \(profile.name)", systemImage: "pencil") { draft = profile.name }
          .labelStyle(.iconOnly).buttonStyle(.borderless).help("Rename profile")
      }
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 2) {
      HStack {
        profileName
        Spacer()
        if profile.compatible && profile.active == 0 {
          Label {
            Text("Connected")
          } icon: {
            Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
          }
        } else {
          Text(profile.compatible ? "\(profile.active) running" : "Check Chrome and Desktop updates")
            .foregroundStyle(.secondary)
        }
        if profile.active > 0 { Button("Stop") { model.manageChrome(profile) } }
      }
      .frame(minHeight: 24)
      Text("\(profile.id.prefix(6)) · v\(profile.version)")
        .foregroundStyle(.secondary).font(.caption)
    }
  }
}

private struct WorkspacePicker: View {
  @ObservedObject var model: DesktopModel
  @Environment(\.displayScale) private var displayScale
  @State private var selection: String?
  @State private var hoveredWorkspace: String?

  private var selectionIsAvailable: Bool {
    model.organizations.contains { $0.id == selection }
  }

  var body: some View {
    VStack(spacing: 0) {
      VStack(alignment: .leading, spacing: 20) {
        VStack(alignment: .leading, spacing: 6) {
          Text(
            model.organizationID == nil
              ? String(localized: "Select a workspace") : String(localized: "Switch workspace")
          )
            .font(.system(size: 20, weight: .semibold))
          Text("Where would you like this Mac to appear?")
            .font(.system(size: 13)).foregroundStyle(.secondary)
          if !model.email.isEmpty {
            Text(model.email)
              .font(.system(size: 12, weight: .medium))
              .foregroundStyle(.secondary)
              .lineLimit(1)
              .truncationMode(.middle)
          }
        }
        if model.organizations.isEmpty {
          VStack(spacing: 10) {
            Image(systemName: "square.stack.3d.up")
              .font(.system(size: 26)).foregroundStyle(.secondary)
            Text("No workspaces available").font(.system(size: 14, weight: .medium))
            Text("Join a workspace in Okou, then try again.")
              .font(.system(size: 12)).foregroundStyle(.secondary)
          }.frame(maxWidth: .infinity).padding(.vertical, 24)
        } else {
          ScrollView {
            VStack(spacing: 0) {
              ForEach(model.organizations, id: \.id) { workspace in
                if workspace.id != model.organizations.first?.id {
                  Divider().padding(.leading, 66)
                }
                workspaceRow(id: workspace.id, name: workspace.name)
              }
            }
          }
          .frame(
            height: min(
              CGFloat(model.organizations.count) * 64
                + CGFloat(model.organizations.count - 1) / displayScale, 256)
          )
          .background(Color(nsColor: .controlBackgroundColor))
          .clipShape(RoundedRectangle(cornerRadius: 10))
          .overlay {
            RoundedRectangle(cornerRadius: 10).stroke(
              Color(nsColor: .separatorColor), lineWidth: 1 / displayScale)
          }
        }
        if let error = model.error {
          Label(error, systemImage: "exclamationmark.circle")
            .font(.system(size: 12)).foregroundStyle(.red).fixedSize(
              horizontal: false, vertical: true)
        }
      }
      .frame(maxWidth: .infinity, alignment: .leading).padding(24)
      HStack(spacing: 10) {
        Button("Sign out") { model.signOut() }
        Spacer()
        Button("Cancel") { model.showWorkspaces = false }
          .keyboardShortcut(.cancelAction)
        Button {
          if let selection, selectionIsAvailable { model.chooseWorkspace(selection) }
        } label: {
          HStack(spacing: 6) {
            if model.busy { ProgressView().controlSize(.small) }
            if model.busy {
              Text("Switching…")
            } else if model.organizationID == nil {
              Text("Continue")
            } else {
              Text("Switch")
            }
          }
        }
        .buttonStyle(.borderedProminent)
        .keyboardShortcut(.defaultAction).disabled(!selectionIsAvailable)
      }
      .padding(.horizontal, 24).padding(.vertical, 16)
      .overlay(alignment: .top) {
        Divider()
      }
    }
    .frame(width: 440)
    .background(Color(nsColor: .windowBackgroundColor))
    .disabled(model.busy).interactiveDismissDisabled(model.busy)
    .onAppear { selection = model.organizationID }
  }

  private func workspaceRow(id: String, name: String) -> some View {
    let selected = selection == id
    let current = model.organizationID == id
    return Button {
      selection = id
    } label: {
      HStack(spacing: 12) {
        Text(name.prefix(1).uppercased()).font(.system(size: 17, weight: .semibold))
          .frame(width: 36, height: 36)
          .background(Color.accentColor.opacity(0.14), in: RoundedRectangle(cornerRadius: 8))
        Text(name).font(.system(size: 14, weight: .medium)).lineLimit(1)
          .frame(maxWidth: .infinity, alignment: .leading)
        if current {
          Text("Current").font(.system(size: 11)).foregroundStyle(.secondary)
        }
        Image(systemName: selected ? "checkmark.circle.fill" : "circle")
          .font(.system(size: 18))
          .foregroundStyle(selected ? Color.accentColor : Color.secondary)
      }
      .padding(.horizontal, 16).frame(height: 64).contentShape(Rectangle())
      .background(
        selected ? Color.accentColor.opacity(0.12) : hoveredWorkspace == id ? Color.primary.opacity(0.035) : .clear
      )
    }
    .buttonStyle(.plain).help(name)
    .accessibilityLabel(current ? "\(name), current workspace" : name)
    .accessibilityAddTraits(selected ? .isSelected : [])
    .onHover { hoveredWorkspace = $0 ? id : nil }
  }
}

struct BrandImage: View {
  let name: String
  var template = false
  var body: some View {
    if let url = Bundle.main.url(forResource: name, withExtension: "png"),
      let image = NSImage(contentsOf: url)
    {
      Image(nsImage: image)
        .renderingMode(template ? .template : .original)
        .resizable().scaledToFit().accessibilityHidden(true)
    }
  }
}
private struct Radar: View {
  private let brand = Color(red: 1, green: 0.647, blue: 0)
  @State private var pulse = false
  var body: some View {
    ZStack {
      Circle().fill(
        RadialGradient(
          colors: [brand.opacity(0.2), brand.opacity(0.09), .clear], center: .center,
          startRadius: 0, endRadius: 110)
      ).frame(width: 220, height: 220).blur(radius: 14)
      ForEach(0..<3) { index in
        Circle().stroke(brand.opacity([0.42, 0.20, 0.09][index]), lineWidth: 1.5)
          .frame(width: CGFloat(118 + index * 48), height: CGFloat(118 + index * 48))
          .scaleEffect(pulse ? 1.035 : 1)
      }
      BrandImage(name: "symbol").frame(width: 104, height: 104).scaleEffect(pulse ? 1.03 : 1)
    }.onAppear {
      withAnimation(.easeInOut(duration: 3.4).repeatForever(autoreverses: true)) { pulse = true }
    }
  }
}
extension View {
  func card() -> some View {
    background(Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 9)).overlay {
      RoundedRectangle(cornerRadius: 9).stroke(Color(nsColor: .separatorColor), lineWidth: 1)
    }
  }
  fileprivate func permissionRow() -> some View {
    padding(10).frame(minHeight: 58).background(
      Color(nsColor: .windowBackgroundColor), in: RoundedRectangle(cornerRadius: 7)
    ).overlay { RoundedRectangle(cornerRadius: 7).stroke(Color(nsColor: .separatorColor), lineWidth: 1) }
  }
}

private enum LogDetailTab: Hashable {
  case output
  case command
  case details

  var label: String {
    switch self {
    case .output: return "Output"
    case .command: return "Command"
    case .details: return "Details"
    }
  }
}

private enum SplitResizeAxis {
  case horizontal
  case vertical

  var cursor: NSCursor {
    switch self {
    case .horizontal: return .resizeLeftRight
    case .vertical: return .resizeUpDown
    }
  }

  var accessibilityLabel: String {
    switch self {
    case .horizontal: return "Resize logs sidebar"
    case .vertical: return "Resize logs detail panel"
    }
  }

  func coordinate(of point: NSPoint) -> CGFloat {
    switch self {
    case .horizontal: return point.x
    case .vertical: return point.y
    }
  }
}

private struct LogsSplitResizeHandle: NSViewRepresentable {
  let axis: SplitResizeAxis
  let onDragStart: () -> Void
  let onDragChanged: (CGFloat) -> Void
  let onDragEnded: (CGFloat) -> Void
  let onDragCancelled: () -> Void
  let onDoubleClick: () -> Void
  let onHoverChanged: (Bool) -> Void

  func makeNSView(context: Context) -> LogsSplitResizeHandleView {
    let view = LogsSplitResizeHandleView(axis: axis)
    applyCallbacks(to: view)
    return view
  }

  func updateNSView(_ nsView: LogsSplitResizeHandleView, context: Context) {
    nsView.axis = axis
    applyCallbacks(to: nsView)
  }

  private func applyCallbacks(to view: LogsSplitResizeHandleView) {
    view.onDragStart = onDragStart
    view.onDragChanged = onDragChanged
    view.onDragEnded = onDragEnded
    view.onDragCancelled = onDragCancelled
    view.onDoubleClick = onDoubleClick
    view.onHoverChanged = onHoverChanged
  }
}

private final class LogsSplitResizeHandleView: NSView {
  var axis: SplitResizeAxis {
    didSet {
      if oldValue != axis {
        setAccessibilityLabel(axis.accessibilityLabel)
        window?.invalidateCursorRects(for: self)
      }
    }
  }
  var onDragStart: (() -> Void)?
  var onDragChanged: ((CGFloat) -> Void)?
  var onDragEnded: ((CGFloat) -> Void)?
  var onDragCancelled: (() -> Void)?
  var onDoubleClick: (() -> Void)?
  var onHoverChanged: ((Bool) -> Void)?

  private var trackingArea: NSTrackingArea?
  private var dragStartCoord: CGFloat?
  private var didDrag = false
  private var isHovered = false

  init(axis: SplitResizeAxis) {
    self.axis = axis
    super.init(frame: .zero)
    setAccessibilityElement(true)
    setAccessibilityRole(.splitter)
    setAccessibilityLabel(axis.accessibilityLabel)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) {
    fatalError("init(coder:) has not been implemented")
  }

  override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

  override func resetCursorRects() {
    super.resetCursorRects()
    addCursorRect(bounds, cursor: axis.cursor)
  }

  override func updateTrackingAreas() {
    super.updateTrackingAreas()
    if let existing = trackingArea { removeTrackingArea(existing) }
    let area = NSTrackingArea(
      rect: bounds,
      options: [.mouseEnteredAndExited, .activeInKeyWindow, .inVisibleRect],
      owner: self,
      userInfo: nil)
    addTrackingArea(area)
    trackingArea = area
  }

  override func viewWillMove(toWindow newWindow: NSWindow?) {
    super.viewWillMove(toWindow: newWindow)
    if newWindow == nil {
      dragStartCoord = nil
      didDrag = false
      isHovered = false
    }
  }

  override func mouseEntered(with event: NSEvent) {
    isHovered = true
    onHoverChanged?(true)
  }

  override func mouseExited(with event: NSEvent) {
    isHovered = false
    if dragStartCoord == nil {
      onHoverChanged?(false)
    }
  }

  override func mouseDown(with event: NSEvent) {
    if event.clickCount == 2 {
      dragStartCoord = nil
      didDrag = false
      onDoubleClick?()
      return
    }
    dragStartCoord = axis.coordinate(of: NSEvent.mouseLocation)
    didDrag = false
    axis.cursor.set()
    onDragStart?()
  }

  override func mouseDragged(with event: NSEvent) {
    guard let start = dragStartCoord else { return }
    didDrag = true
    axis.cursor.set()
    onDragChanged?(axis.coordinate(of: NSEvent.mouseLocation) - start)
  }

  override func mouseUp(with event: NSEvent) {
    guard let start = dragStartCoord else { return }
    let dragged = didDrag
    dragStartCoord = nil
    didDrag = false
    if dragged {
      onDragEnded?(axis.coordinate(of: NSEvent.mouseLocation) - start)
    } else {
      onDragCancelled?()
    }
    let inside = bounds.contains(convert(event.locationInWindow, from: nil))
    isHovered = inside
    onHoverChanged?(inside)
    window?.invalidateCursorRects(for: self)
    if !inside {
      NSCursor.arrow.set()
    }
  }
}
