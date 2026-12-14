import AppKit
import OkouCore
import SwiftUI

private let foreground = Color(red: 0.149, green: 0.133, blue: 0.114)
private let muted = Color(red: 0.40, green: 0.44, blue: 0.52)
private let brand = Color(red: 1, green: 0.647, blue: 0)

struct DesktopView: View {
  static let titlebarExtension: CGFloat = 4
  @Environment(\.displayScale) private var displayScale
  @ObservedObject var model: DesktopModel
  @State private var selectedLogId: String?
  @State private var selectedThreadFilter: LogsThreadFilter = .all
  @State private var logSearchQuery = ""
  @State private var selectedDetailTab: LogDetailTab = .output
  @State private var showPermissions = false
  @State private var hoveredService: ServicePolicy.Service?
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
  var body: some View {
    VStack(spacing: 0) {
      Color(nsColor: .windowBackgroundColor).frame(height: Self.titlebarExtension)
        .overlay(alignment: .bottom) {
          Rectangle().fill(foreground.opacity(0.1)).frame(height: 1 / displayScale)
        }
      Group {
        if model.compatibility.required {
          requiredUpgrade
        } else if model.preparing {
          VStack(spacing: 18) {
            BrandImage(name: "symbol").frame(width: 92, height: 92)
            ProgressView().controlSize(.small)
            Text("Preparing").font(.system(size: 18, weight: .semibold))
          }.frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if model.ready && model.windowMode == .logs {
          VStack(spacing: 0) {
            logsView
            footerBar.padding(.horizontal, 20)
              .background(Color(red: 1, green: 0.996, blue: 0.992))
          }
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if model.ready && model.windowMode == .settings {
          settingsView
        } else {
          GeometryReader { geometry in
            ScrollView {
              VStack(spacing: 16) {
                if model.ready {
                  hero(height: geometry.size.height - 20).frame(minHeight: 460)
                } else {
                  accountCard
                  permissionCard
                }
                if let error = model.error ?? model.runtime.lastError {
                  HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.circle")
                    Text(error).frame(maxWidth: .infinity, alignment: .leading)
                    Button("Details") { model.showDiagnostics = true }
                  }.font(.system(size: 13)).padding(10)
                    .foregroundStyle(Color(red: 0.57, green: 0.25, blue: 0.05))
                    .background(
                      Color(red: 1, green: 0.984, blue: 0.922),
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
      .background(
        LinearGradient(
          colors: [
            Color(red: 0.998, green: 0.997, blue: 0.996),
            Color(red: 0.980, green: 0.961, blue: 0.953),
          ], startPoint: .top, endPoint: .bottom)
      )
    }
    .font(.system(size: 14)).foregroundStyle(foreground)
    .preferredColorScheme(.light)
    .sheet(isPresented: $model.showWorkspaces) { WorkspacePicker(model: model) }
    .sheet(isPresented: $model.showDiagnostics) { diagnostics }
  }
  private var requiredUpgrade: some View {
    VStack(spacing: 20) {
      BrandImage(name: "symbol").frame(width: 76, height: 76)
      VStack(spacing: 10) {
        Text("Update Okou to continue").font(.system(size: 28, weight: .semibold))
        Text(
          "Computer Use is paused on this version. Okou will finish any current command, then install the update and restart automatically."
        )
        .foregroundStyle(muted).multilineTextAlignment(.center).lineSpacing(4)
        if let minimum = model.compatibility.minimumSupportedVersion {
          Text("Installed \(model.version) · Requires \(minimum) or later")
            .font(.system(size: 12)).foregroundStyle(muted)
        }
      }
      VStack(spacing: 12) {
        if !model.upgradePhase.failed {
          if let progress = model.upgradePhase.progress {
            ProgressView(value: progress).tint(brand)
          } else {
            ProgressView().controlSize(.small)
          }
        }
        Text(model.upgradePhase.label).font(.system(size: 13))
          .foregroundStyle(muted).multilineTextAlignment(.center)
        if model.upgradePhase.failed {
          HStack(spacing: 12) {
            Button("Retry update") { model.retryRequiredUpgrade() }
              .buttonStyle(BrandButtonStyle()).disabled(model.compatibilityChecking)
            Button("Download latest") { model.downloadLatest() }
              .buttonStyle(WorkspaceButtonStyle(primary: false))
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
            Text(organization).foregroundStyle(muted).font(.system(size: 12))
          }
          Spacer()
          Button("Switch workspace") { model.switchWorkspace() }.disabled(model.busy)
          Button("Sign out") { model.signOut() }.disabled(model.busy)
        }
      } else if model.signedIn {
        Text("Select a workspace").font(.system(size: 24, weight: .semibold))
        Text("Choose the workspace that should receive this Mac as a Computer Use runtime.")
          .foregroundStyle(muted).font(.system(size: 14)).lineSpacing(3)
        if !model.email.isEmpty {
          Text(model.email)
            .font(.system(size: 12, weight: .medium))
            .foregroundStyle(muted)
            .lineLimit(1)
            .truncationMode(.middle)
        }
        HStack(spacing: 12) {
          Button {
            model.switchWorkspace()
          } label: {
            Label("Select workspace", systemImage: "building.2")
          }.buttonStyle(BrandButtonStyle()).disabled(model.busy)
          Button("Sign out") { model.signOut() }
            .buttonStyle(WorkspaceButtonStyle(primary: false))
            .disabled(model.busy)
        }
      } else {
        Text(model.busy ? "Finish signing in" : "Sign in to Okou")
          .font(.system(size: 24, weight: .semibold))
        Text("Connect this Mac to an Okou account before Computer Use can register a runtime.")
          .foregroundStyle(muted).font(.system(size: 14)).lineSpacing(3)
        Button {
          model.signIn()
        } label: {
          Label("Sign in", systemImage: "arrow.up.right.square")
        }.buttonStyle(BrandButtonStyle()).disabled(model.busy)
      }
    }.padding(18).frame(maxWidth: .infinity, alignment: .leading).card()
  }
  private var permissionCard: some View {
    VStack(alignment: .leading, spacing: 12) {
      kicker(2, "Permissions", ready: model.permissionsReady)
      Text("Allow Computer Use on this Mac").font(.system(size: 24, weight: .semibold))
      Text("Grant Accessibility and Screen Recording so Okou can inspect and control app windows.")
        .foregroundStyle(muted)
      permissionRow(
        title: "Accessibility", subtitle: "Read and interact with app controls.",
        granted: model.permissions["accessibility"].bool == true, screen: false)
      permissionRow(
        title: "Screen Recording", subtitle: "Capture app window screenshots for Computer Use.",
        granted: model.permissions["screenRecording"].bool == true, screen: true)
    }.padding(18).frame(maxWidth: .infinity, alignment: .leading).card()
      .disabled(!model.signedIn || model.organization == nil || model.busy).opacity(
        model.signedIn && model.organization != nil ? 1 : 0.65)
  }
  private func permissionRow(title: String, subtitle: String, granted: Bool, screen: Bool)
    -> some View
  {
    HStack {
      VStack(alignment: .leading, spacing: 3) {
        Text(title).fontWeight(.semibold)
        Text(subtitle).font(.system(size: 12)).foregroundStyle(muted)
      }
      Spacer()
      Label(
        granted ? "Granted" : "Required",
        systemImage: granted ? "checkmark" : "exclamationmark.circle"
      )
      .font(.system(size: 12, weight: .semibold)).padding(.horizontal, 9).padding(.vertical, 5)
      .foregroundStyle(granted ? Color.green : Color.orange)
      .background(granted ? Color.green.opacity(0.08) : Color.orange.opacity(0.08), in: Capsule())
      if !granted { Button("Allow") { model.requestPermission(screenRecording: screen) } }
      Button("Open settings") {
        model.openPermissionSettings(screen ? "ScreenCapture" : "Accessibility")
      }
    }.permissionRow()
  }
  private func hero(height: CGFloat) -> some View {
    VStack(spacing: 0) {
      VStack(spacing: 0) {
        if model.online {
          let size: CGFloat = (model.accessState?.services?.count ?? 0) > 1 && (model.accessState?.batchAccess != true || showPermissions) ? min(144, max(64, height - 458)) : 240
          Radar().scaleEffect(size / 240).frame(width: size, height: size)
        } else {
          BrandImage(name: "symbol").frame(width: 108, height: 108)
            .background(
              Color(red: 0.980, green: 0.961, blue: 0.953), in: RoundedRectangle(cornerRadius: 26)
            )
            .overlay {
              RoundedRectangle(cornerRadius: 26).stroke(foreground.opacity(0.08), lineWidth: 1)
            }
            .opacity(0.62).padding(.bottom, 24)
        }
        Text(model.online ? model.deviceName : "Offline").font(.system(size: 17, weight: .semibold))
          .padding(.top, model.online ? 24 : 0)
          .foregroundStyle(model.online ? foreground : muted)
        if model.online {
          HStack(spacing: 6) {
            Circle().fill(model.runtime.status == "online" ? Color.green : brand).frame(
              width: 7, height: 7)
            Text(model.statusLabel)
          }
          .font(.system(size: 12.5)).foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
          .padding(.top, 6)
          if let access = model.accessState {
            if let services = access.services {
              serviceAccessCard(access, services: services).padding(.top, 20)
            } else {
              remoteAccessCard(access).padding(.top, 20)
            }
          }
        } else {
          Button {
            model.goOnline()
          } label: {
            Label("Go online", systemImage: "play.fill")
          }
          .buttonStyle(GoOnlineButtonStyle()).padding(.top, 22).disabled(
            model.busy || model.runtime.status == "disabled")
        }
      }.frame(maxWidth: .infinity, minHeight: height - 52)
      footerBar
    }
  }
  private func accessMenu(_ target: ServicePolicy.Service, title: String, label: String) -> some View {
    Menu {
      ForEach(ServiceAccessOption.allCases, id: \.self) { option in
        Button(option.title) { model.setAccess(.service(target, option)) }
      }
    } label: {
      HStack {
        Text(label).monospacedDigit().lineLimit(2)
        Spacer()
        Image(systemName: "chevron.down").foregroundStyle(muted)
      }
      .padding(.horizontal, 12).frame(width: target == .all ? 218 : 180, height: 36)
      .contentShape(Rectangle())
      .background(hoveredService == target ? foreground.opacity(0.035) : .clear,
                  in: RoundedRectangle(cornerRadius: 8))
      .overlay { RoundedRectangle(cornerRadius: 8).stroke(foreground.opacity(0.18)) }
    }
    .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden).frame(width: target == .all ? 218 : 180)
    .onHover { hoveredService = $0 ? target : nil }
    .accessibilityLabel(title)
    .accessibilityValue(label)
    .disabled(model.accessUpdating)
  }

  private func serviceAccessCard(_ access: RemoteDeviceAccessState, services: [ServicePolicy]) -> some View {
    VStack(alignment: .leading, spacing: 0) {
      if access.batchAccess {
        HStack {
          Button {
            showPermissions.toggle()
          } label: {
            HStack(spacing: 6) {
              Image(systemName: showPermissions ? "chevron.down" : "chevron.right").font(.caption)
              Text("Agent access").font(.system(size: 14, weight: .medium))
            }
          }
          .buttonStyle(.plain)
          .help(showPermissions ? "Hide permissions" : "Manage individual permissions")
          Spacer()
          accessMenu(.all, title: "Agent access", label: access.batchLabel(at: model.accessNow))
        }.frame(height: 52)
        if showPermissions {
          Divider()
          Text("Commands can still read and write files when file access is off.")
            .font(.caption).foregroundStyle(muted).fixedSize(horizontal: false, vertical: true).padding(.vertical, 6)
        }
      } else if services.first?.service != .mac {
        HStack {
          Text(access.ownerAccess ? "Agent permissions" : "Permissions").font(.system(size: 16, weight: .semibold))
          Spacer()
          Text(access.serviceSummary(at: model.accessNow)).foregroundStyle(muted)
        }.frame(height: 44)
        Divider()
      }
      ForEach(access.batchAccess && !showPermissions ? [] : services, id: \.service) { policy in
        if policy.service != services.first?.service { Divider() }
        HStack(spacing: 10) {
          if policy.service != .mac {
            Image(systemName: serviceIcon(policy.service)).frame(width: 18)
          }
          VStack(alignment: .leading, spacing: 2) {
            Text(policy.title).font(.system(size: 14, weight: .medium))
            if policy.service == .desktop { ScreenSharingStatus() }
          }
          Spacer()
          accessMenu(policy.service, title: policy.title, label: policy.label(at: model.accessNow))
        }.frame(height: 52)
      }
      accessError
    }
    .foregroundStyle(foreground)
    .padding(.horizontal, 22).padding(.vertical, 8)
    .frame(maxWidth: 488)
    .background(.white.opacity(0.95), in: RoundedRectangle(cornerRadius: 24))
    .overlay { RoundedRectangle(cornerRadius: 24).stroke(foreground.opacity(0.12)) }
  }

  private func serviceIcon(_ service: ServicePolicy.Service) -> String {
    switch service {
    case .exec: return "terminal"
    case .fs: return "folder"
    case .resources: return "chart.bar"
    case .forward: return "arrow.left.arrow.right"
    case .desktop: return "desktopcomputer"
    default: return "lock"
    }
  }

  @ViewBuilder private var accessError: some View {
    if let message = model.accessError {
      Text(message).font(.system(size: 11.5))
        .foregroundStyle(Color(red: 0.863, green: 0.149, blue: 0.149)).lineLimit(2)
    }
  }

  private func remoteAccessCard(_ access: RemoteDeviceAccessState) -> some View {
    let phase = access.phase(at: model.accessNow)
    let accent = Color(red: 0.706, green: 0.325, blue: 0.035)
    return VStack(alignment: .leading, spacing: 10) {
      HStack(spacing: 8) {
        Circle()
          .fill(phase.isOpen ? brand : Color(red: 0.604, green: 0.639, blue: 0.686))
          .frame(width: 7, height: 7)
        Group {
          switch phase {
          case .timed(_, _, let label):
            HStack(spacing: 0) {
              Text("Access allowed · ").foregroundStyle(foreground)
              Text(label)
                .foregroundStyle(accent)
            }
          case .always:
            HStack(spacing: 0) {
              Text("Access allowed · ").foregroundStyle(foreground)
              Text("Always").foregroundStyle(accent)
            }
          case .off:
            Text("Access off")
              .foregroundStyle(muted)
          }
        }
        .font(.system(size: 12.5, weight: .semibold))
        .monospacedDigit()
        Spacer()
        if phase.isOpen {
          AccessActionChip(
            label: RemoteDeviceAccessOption.off.shortLabel,
            style: .ghost,
            disabled: model.accessUpdating
          ) {
            model.setAccess(.device(.off))
          }
        }
      }
      Rectangle().fill(foreground.opacity(0.07)).frame(height: 1 / displayScale)
      HStack(spacing: 6) {
        Text(phase.isOpen ? "Extend to" : "Allow for")
          .font(.system(size: 12))
          .foregroundStyle(muted)
        Spacer()
        ForEach(
          [
            RemoteDeviceAccessOption.hours1,
            .hours2,
            .hours24,
            .always,
          ], id: \.self
        ) { option in
          AccessActionChip(
            label: option.shortLabel,
            style: option == .always && phase == .always ? .active : .neutral,
            disabled: model.accessUpdating
          ) {
            model.setAccess(.device(option))
          }
        }
      }
      accessError
    }
    .padding(.horizontal, 14)
    .padding(.vertical, 12)
    .frame(maxWidth: 380)
    .background(.white.opacity(0.95), in: RoundedRectangle(cornerRadius: 14))
    .overlay {
      RoundedRectangle(cornerRadius: 14).stroke(
        foreground.opacity(0.09), lineWidth: 1 / displayScale)
    }
  }
  private var footerBar: some View {
    HStack {
      if !model.online {
        Circle().fill(model.permissionsReady ? Color.green : brand).frame(width: 7, height: 7)
      }
      Text(model.email + (model.organization.map { " · " + $0 } ?? "")).font(.system(size: 12))
        .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686)).lineLimit(1)
      Spacer()
    }.frame(height: 52).overlay(alignment: .top) {
      Rectangle().fill(foreground.opacity(0.08)).frame(height: 1 / displayScale)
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
            .foregroundStyle(muted.opacity(0.6))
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
              .background(Color(red: 0.980, green: 0.976, blue: 0.969))

              Rectangle()
                .fill(
                  (isHoveringLogsSidebarDivider || logsSidebarDragStartWidth != nil)
                    ? foreground.opacity(0.22)
                    : foreground.opacity(0.085)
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
            .background(.white)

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
          Rectangle()
            .fill(foreground.opacity(0.08))
            .frame(height: 1 / displayScale)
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
              .foregroundStyle(muted)
          } else if runningCount > 0 {
            Circle().fill(brand).frame(width: 7, height: 7)
          } else if failedCount > 0 {
            Circle().fill(Color(red: 0.863, green: 0.149, blue: 0.149)).frame(width: 7, height: 7)
          } else {
            Text("#")
              .font(.system(size: 11.5, weight: .semibold))
              .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
          }
        }
        .frame(width: 14, height: 14)

        Text(title)
          .font(.system(size: 12.5, weight: selected ? .semibold : .regular))
          .foregroundStyle(foreground)
          .lineLimit(1)
          .truncationMode(.tail)
          .frame(maxWidth: .infinity, alignment: .leading)

        Text("\(count)")
          .font(.system(size: 11))
          .monospacedDigit()
          .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
      }
      .padding(.horizontal, 9)
      .padding(.vertical, 7)
      .contentShape(Rectangle())
      .background(
        selected
          ? brand.opacity(0.13)
          : hoveredThreadFilter == filter ? foreground.opacity(0.045) : .clear,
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
            showDirectoryColumn: showDirectoryColumn,
            dividerThickness: dividerThickness)

          if entries.isEmpty {
            VStack(spacing: 8) {
              Text("No matching commands")
                .font(.system(size: 13.5, weight: .medium))
                .foregroundStyle(muted)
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
                  ? foreground.opacity(0.24)
                  : foreground.opacity(0.12)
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
          .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
        TextField("Filter commands", text: $logSearchQuery)
          .textFieldStyle(.plain)
          .font(.system(size: 12.5))
        if !logSearchQuery.isEmpty {
          Button {
            logSearchQuery = ""
          } label: {
            Image(systemName: "xmark.circle.fill")
              .font(.system(size: 12))
              .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
          }
          .buttonStyle(.plain)
        }
      }
      .padding(.horizontal, 9)
      .frame(width: 240, height: 26)
      .background(Color(red: 0.976, green: 0.980, blue: 0.984), in: RoundedRectangle(cornerRadius: 7))
      .overlay {
        RoundedRectangle(cornerRadius: 7)
          .stroke(foreground.opacity(0.085), lineWidth: dividerThickness)
      }

      Spacer()

      if runningCount > 0 {
        HStack(spacing: 5) {
          Circle().fill(brand).frame(width: 6, height: 6)
          Text("\(runningCount) running")
            .font(.system(size: 11.5, weight: .medium))
            .foregroundStyle(Color(red: 0.706, green: 0.412, blue: 0))
        }
      }

      Text("\(count) \(count == 1 ? "command" : "commands")")
        .font(.system(size: 11.5))
        .monospacedDigit()
        .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))

      Button("Clear") {
        selectedLogId = nil
        model.clearLogEntries()
      }
      .buttonStyle(LogActionButtonStyle(destructive: false))
    }
    .padding(.horizontal, 14)
    .frame(height: 40)
    .background(Color(red: 0.988, green: 0.984, blue: 0.980))
    .overlay(alignment: .bottom) {
      Rectangle().fill(foreground.opacity(0.085)).frame(height: dividerThickness)
    }
  }

  private func logsTableHeader(
    showThreadColumn: Bool,
    showDirectoryColumn: Bool,
    dividerThickness: CGFloat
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
    .foregroundStyle(muted)
    .padding(.horizontal, 14)
    .frame(height: 30)
    .background(Color(red: 0.988, green: 0.984, blue: 0.980))
    .overlay(alignment: .bottom) {
      Rectangle().fill(foreground.opacity(0.085)).frame(height: dividerThickness)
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
          .foregroundStyle(muted)
          .lineLimit(1)
          .frame(width: 78, alignment: .leading)

        if showThreadColumn {
          Group {
            if let threadLabel = entry.displayThreadLabel {
              Text(threadLabel)
                .font(.system(size: 11.5))
                .foregroundStyle(Color(red: 0.294, green: 0.333, blue: 0.388))
                .lineLimit(1)
                .truncationMode(.tail)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(
                  Color(red: 0.976, green: 0.980, blue: 0.984),
                  in: RoundedRectangle(cornerRadius: 5)
                )
                .overlay {
                  RoundedRectangle(cornerRadius: 5)
                    .stroke(foreground.opacity(0.06), lineWidth: dividerThickness)
                }
            } else {
              Text("—")
                .font(.system(size: 11.5))
                .foregroundStyle(Color(red: 0.604, green: 0.639, blue: 0.686))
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
          .foregroundStyle(foreground)
          .lineLimit(1)
          .truncationMode(.tail)
          .frame(maxWidth: .infinity, alignment: .leading)

        if showDirectoryColumn {
          Text(entry.displayLocation ?? "—")
            .font(.system(size: 11.5, design: .monospaced))
            .foregroundStyle(muted)
            .lineLimit(1)
            .truncationMode(.middle)
            .frame(width: 148, alignment: .leading)
        }

        Text(entry.durationText() ?? (entry.status == .running ? "…" : "—"))
          .font(.system(size: 11.5, design: .monospaced))
          .monospacedDigit()
          .foregroundStyle(muted)
          .lineLimit(1)
          .frame(width: 66, alignment: .trailing)
      }
      .padding(.horizontal, 14)
      .frame(height: 34)
      .contentShape(Rectangle())
      .background(
        selected
          ? brand.opacity(0.13)
          : hoveredLogId == entry.id
            ? Color(red: 0.976, green: 0.980, blue: 0.984)
            : isEven ? Color(red: 0.980, green: 0.976, blue: 0.969).opacity(0.45) : .white
      )
      .overlay(alignment: .bottom) {
        Rectangle().fill(foreground.opacity(0.045)).frame(height: dividerThickness)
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
    let style: (bg: Color, fg: Color) = {
      switch kind {
      case .exec:
        return (Color(red: 0.933, green: 0.949, blue: 1), Color(red: 0.216, green: 0.188, blue: 0.639))
      case .shell:
        return (Color(red: 0.925, green: 0.992, blue: 0.961), Color(red: 0.024, green: 0.373, blue: 0.275))
      case .upload:
        return (Color(red: 1, green: 0.984, blue: 0.922), Color(red: 0.573, green: 0.251, blue: 0.055))
      case .download:
        return (Color(red: 0.941, green: 0.976, blue: 1), Color(red: 0.027, green: 0.349, blue: 0.522))
      case .pipe:
        return (Color(red: 0.980, green: 0.961, blue: 1), Color(red: 0.420, green: 0.129, blue: 0.659))
      case .desktop:
        return (Color(red: 0.976, green: 0.980, blue: 0.984), Color(red: 0.294, green: 0.333, blue: 0.388))
      }
    }()
    return Text(kind.label)
      .font(.system(size: 11, weight: .medium))
      .foregroundStyle(style.fg)
      .padding(.horizontal, 7)
      .frame(height: 19)
      .background(style.bg, in: RoundedRectangle(cornerRadius: 5))
  }

  private func logStatusIndicator(_ status: CommandLogEntry.Status) -> some View {
    ZStack {
      switch status {
      case .running:
        ProgressView().controlSize(.mini).scaleEffect(0.65)
      case .succeeded:
        Circle().fill(Color.green).frame(width: 7, height: 7)
      case .failed:
        Circle().fill(Color(red: 0.863, green: 0.149, blue: 0.149)).frame(width: 7, height: 7)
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
        .fill(foreground.opacity(0.14))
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
              .foregroundStyle(statusColor(for: entry.status))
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
          .foregroundStyle(muted)
        }
        .frame(maxWidth: .infinity, alignment: .leading)

        HStack(spacing: 6) {
          if entry.status == .running, let pid = entry.stoppablePID {
            Button("Stop") { model.stopRemoteProcess(pid: pid) }
              .buttonStyle(LogActionButtonStyle(destructive: true))
          }
          if let threadId = entry.threadId {
            Button("Open thread") { model.openThread(id: threadId) }
              .buttonStyle(LogActionButtonStyle(destructive: false))
          }
          Button(copiedLogId == entry.id ? "Copied" : "Copy") {
            copyLogEntry(entry)
          }
          .buttonStyle(LogActionButtonStyle(destructive: false))

          Button {
            selectedLogId = nil
          } label: {
            Image(systemName: "chevron.down")
              .font(.system(size: 11, weight: .semibold))
              .foregroundStyle(muted)
              .frame(width: 26, height: 26)
              .background(
                hoveredCollapseDetail
                  ? Color(red: 0.976, green: 0.980, blue: 0.984) : .clear,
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
        ForEach(availableTabs, id: \.self) { tab in
          let isActive = activeTab == tab
          Button(tab.label) {
            selectedDetailTab = tab
          }
          .buttonStyle(.plain)
          .font(.system(size: 12, weight: .medium))
          .foregroundStyle(isActive ? .white : muted)
          .padding(.horizontal, 10)
          .frame(height: 24)
          .background(
            isActive ? foreground : .clear,
            in: RoundedRectangle(cornerRadius: 6))
        }
        Spacer()
        if let threadLabel = entry.displayThreadLabel {
          Text(threadLabel)
            .font(.system(size: 11.5))
            .foregroundStyle(muted)
            .lineLimit(1)
            .truncationMode(.tail)
        }
      }
      .padding(.horizontal, 16)
      .padding(.bottom, 8)
      .overlay(alignment: .bottom) {
        Rectangle().fill(foreground.opacity(0.085)).frame(height: dividerThickness)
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
                    .foregroundStyle(muted)
                  Spacer()
                  Button("Reveal in Finder") {
                    model.revealLogFile(at: truncatedPath)
                  }
                  .buttonStyle(.plain)
                  .font(.system(size: 12, weight: .semibold))
                  .foregroundStyle(Color(red: 0.706, green: 0.412, blue: 0))
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(
                  Color(red: 0.980, green: 0.976, blue: 0.969),
                  in: RoundedRectangle(cornerRadius: 8)
                )
                .overlay {
                  RoundedRectangle(cornerRadius: 8)
                    .stroke(foreground.opacity(0.085), lineWidth: dividerThickness)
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
                  .buttonStyle(LogActionButtonStyle(destructive: false))
                }
                Text(commandText)
                  .font(.system(size: 12, design: .monospaced))
                  .foregroundStyle(foreground)
                  .lineSpacing(3)
                  .textSelection(.enabled)
                  .frame(maxWidth: .infinity, alignment: .leading)
                  .padding(12)
                  .background(
                    Color(red: 0.976, green: 0.980, blue: 0.984),
                    in: RoundedRectangle(cornerRadius: 8)
                  )
                  .overlay {
                    RoundedRectangle(cornerRadius: 8)
                      .stroke(foreground.opacity(0.085), lineWidth: dividerThickness)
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
    .background(.white)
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
          Rectangle().fill(foreground.opacity(0.085)).frame(height: dividerThickness)
        }
        HStack(spacing: 12) {
          Text(row.label)
            .font(.system(size: 12.5))
            .foregroundStyle(row.value.isEmpty ? foreground : muted)
            .textSelection(.enabled)
          Spacer()
          if !row.value.isEmpty {
            Text(row.value)
              .font(.system(size: 12, design: .monospaced))
              .foregroundStyle(foreground)
              .textSelection(.enabled)
          }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
      }
    }
    .background(.white, in: RoundedRectangle(cornerRadius: 9))
    .overlay {
      RoundedRectangle(cornerRadius: 9)
        .stroke(foreground.opacity(0.085), lineWidth: dividerThickness)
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
          .foregroundStyle(Color(red: 0.549, green: 0.522, blue: 0.490))
      } else {
        if hasStdout {
          Text(text)
            .font(.system(size: 12, design: .monospaced))
            .foregroundStyle(Color(red: 0.929, green: 0.918, blue: 0.902))
            .lineSpacing(3)
        }
        if let errorText, hasStderr {
          Text(errorText)
            .font(.system(size: 12, design: .monospaced))
            .foregroundStyle(Color(red: 0.988, green: 0.647, blue: 0.647))
            .lineSpacing(3)
        }
      }
    }
    .textSelection(.enabled)
    .frame(maxWidth: .infinity, minHeight: 160, alignment: .topLeading)
    .padding(16)
    .background(
      Color(red: 0.110, green: 0.102, blue: 0.094),
      in: RoundedRectangle(cornerRadius: 10))
  }
  private func statusText(for status: CommandLogEntry.Status) -> String {
    switch status {
    case .running: return "Running"
    case .succeeded: return "Succeeded"
    case .failed: return "Failed"
    }
  }
  private func statusColor(for status: CommandLogEntry.Status) -> Color {
    switch status {
    case .running: return Color(red: 0.706, green: 0.412, blue: 0)
    case .succeeded: return Color(red: 0.114, green: 0.478, blue: 0.212)
    case .failed: return Color(red: 0.863, green: 0.149, blue: 0.149)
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
      Section("Permissions") {
        settingsPermissionRow(
          "Accessibility", granted: model.permissions["accessibility"].bool == true, screen: false)
        settingsPermissionRow(
          "Screen Recording", granted: model.permissions["screenRecording"].bool == true,
          screen: true)
        if let id = model.runtime.hostId {
          NativeDesktopSetting(hostId: id, model: model).id(id)
        }
        if model.accessState?.batchAccess == true || model.accessState?.services?.first?.service == .mac {
          ScreenSharingStatus()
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
    .scrollContentBackground(.hidden)
    .frame(maxWidth: 640)
    .frame(maxWidth: .infinity, maxHeight: .infinity)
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
          Button("Allow") { model.requestPermission(screenRecording: screen) }
          Button("Open settings") {
            model.openPermissionSettings(screen ? "ScreenCapture" : "Accessibility")
          }
        }
      }
    }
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
          Text("Local Computer Use runtime diagnostics").foregroundStyle(muted)
          Text(
            "Status: \(model.statusLabel)\nHost ID: \(model.runtime.hostId ?? "Not registered")\nRecovery attempt: \(model.runtime.recoveryAttempt)"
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
  private func kicker(_ number: Int, _ label: String, ready: Bool) -> some View {
    HStack(spacing: 9) {
      ZStack {
        Circle().fill(ready ? Color.green : brand)
        Text(ready ? "✓" : "\(number)").font(.system(size: 12, weight: .bold)).foregroundStyle(
          ready ? .white : foreground)
      }.frame(width: 24, height: 24)
      Text(label).font(.system(size: 12, weight: .semibold)).foregroundStyle(muted)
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
          Text(model.organizationID == nil ? "Select a workspace" : "Switch workspace")
            .font(.system(size: 20, weight: .semibold))
          Text("Choose where this Mac connects to Okou.")
            .font(.system(size: 13)).foregroundStyle(muted)
          if !model.email.isEmpty {
            Text(model.email)
              .font(.system(size: 12, weight: .medium))
              .foregroundStyle(muted)
              .lineLimit(1)
              .truncationMode(.middle)
          }
        }
        if model.organizations.isEmpty {
          VStack(spacing: 10) {
            Image(systemName: "square.stack.3d.up")
              .font(.system(size: 26)).foregroundStyle(muted)
            Text("No workspaces available").font(.system(size: 14, weight: .medium))
            Text("Join a workspace in Okou, then try again.")
              .font(.system(size: 12)).foregroundStyle(muted)
          }.frame(maxWidth: .infinity).padding(.vertical, 24)
        } else {
          ScrollView {
            VStack(spacing: 0) {
              ForEach(model.organizations, id: \.id) { workspace in
                if workspace.id != model.organizations.first?.id {
                  Rectangle().fill(foreground.opacity(0.08))
                    .frame(height: 1 / displayScale).padding(.leading, 66)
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
          .background(.white)
          .clipShape(RoundedRectangle(cornerRadius: 10))
          .overlay {
            RoundedRectangle(cornerRadius: 10).stroke(
              foreground.opacity(0.1), lineWidth: 1 / displayScale)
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
          .buttonStyle(WorkspaceButtonStyle(primary: false))
        Spacer()
        Button("Cancel") { model.showWorkspaces = false }
          .buttonStyle(WorkspaceButtonStyle(primary: false))
          .keyboardShortcut(.cancelAction)
        Button {
          if let selection, selectionIsAvailable { model.chooseWorkspace(selection) }
        } label: {
          HStack(spacing: 6) {
            if model.busy { ProgressView().controlSize(.small) }
            Text(model.busy ? "Switching…" : model.organizationID == nil ? "Continue" : "Switch")
          }
        }
        .buttonStyle(WorkspaceButtonStyle(primary: true))
        .keyboardShortcut(.defaultAction).disabled(!selectionIsAvailable)
      }
      .padding(.horizontal, 24).padding(.vertical, 16)
      .overlay(alignment: .top) {
        Rectangle().fill(foreground.opacity(0.08)).frame(height: 1 / displayScale)
      }
    }
    .frame(width: 440).foregroundStyle(foreground)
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
          .background(brand.opacity(0.14), in: RoundedRectangle(cornerRadius: 8))
        Text(name).font(.system(size: 14, weight: .medium)).lineLimit(1)
          .frame(maxWidth: .infinity, alignment: .leading)
        if current {
          Text("Current").font(.system(size: 11)).foregroundStyle(muted)
        }
        Image(systemName: selected ? "checkmark.circle.fill" : "circle")
          .font(.system(size: 18))
          .foregroundStyle(selected ? brand : foreground.opacity(0.18))
      }
      .padding(.horizontal, 16).frame(height: 64).contentShape(Rectangle())
      .background(
        selected ? brand.opacity(0.08) : hoveredWorkspace == id ? foreground.opacity(0.035) : .clear
      )
    }
    .buttonStyle(.plain).help(name)
    .accessibilityLabel(current ? "\(name), current workspace" : name)
    .accessibilityAddTraits(selected ? .isSelected : [])
    .onHover { hoveredWorkspace = $0 ? id : nil }
  }
}

private struct WorkspaceButtonStyle: ButtonStyle {
  let primary: Bool
  @Environment(\.displayScale) private var displayScale
  @Environment(\.isEnabled) private var isEnabled

  func makeBody(configuration: Configuration) -> some View {
    configuration.label.font(.system(size: 13, weight: .semibold))
      .padding(.horizontal, 14).frame(minWidth: 82).frame(height: 32)
      .foregroundStyle(foreground)
      .background(
        primary
          ? (configuration.isPressed ? brand.opacity(0.8) : brand)
          : (configuration.isPressed ? foreground.opacity(0.06) : .white),
        in: RoundedRectangle(cornerRadius: 7)
      )
      .overlay {
        RoundedRectangle(cornerRadius: 7).stroke(
          primary ? .clear : foreground.opacity(0.12), lineWidth: 1 / displayScale)
      }
      .opacity(isEnabled ? 1 : 0.5)
  }
}

private struct NativeDesktopSetting: View {
  @AppStorage private var enabled: Bool
  @ObservedObject var model: DesktopModel

  init(hostId: String, model: DesktopModel) {
    _enabled = AppStorage(wrappedValue: false, NodeProcessManager.nativeScreenKey(hostId))
    self.model = model
  }

  var body: some View {
    Toggle(isOn: $enabled) {
      Text("Allow native remote desktop")
      Text("When available, your Okou account can view and control this Mac without a VNC password. Shared users still need VNC.")
        .font(.caption).foregroundStyle(.secondary)
    }
    .disabled(!enabled && !model.permissionsReady)
    .onChange(of: enabled) { _, _ in model.refreshNativeScreen() }
  }
}

private struct ScreenSharingStatus: View {
  @State private var available: Bool?
  @State private var refresh = 0

  var body: some View {
    Group {
      switch available {
      case nil:
        Text("Checking Screen Sharing…")
      case true:
        Text("Screen Sharing available")
      case false:
        HStack(spacing: 5) {
          Text("Screen Sharing unavailable")
          Link(
            "Settings",
            destination: URL(string: "x-apple.systempreferences:com.apple.Sharing-Settings.extension")!
          ).foregroundStyle(Color.accentColor)
        }.fixedSize()
      }
    }
    .font(.system(size: 11)).foregroundStyle(muted)
    .onReceive(NotificationCenter.default.publisher(for: NSWindow.didBecomeKeyNotification)) { _ in
      refresh += 1
    }
    .task(id: refresh) {
      let result = await ScreenSharing.isAvailable()
      if !Task.isCancelled { available = result }
    }
  }
}

private struct BrandImage: View {
  let name: String
  var body: some View {
    if let url = Bundle.main.url(forResource: name, withExtension: "png"),
      let image = NSImage(contentsOf: url)
    {
      Image(nsImage: image).resizable().scaledToFit().accessibilityHidden(true)
    }
  }
}
private struct Radar: View {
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
private struct BrandButtonStyle: ButtonStyle {
  func makeBody(configuration: Configuration) -> some View {
    configuration.label.font(.system(size: 13, weight: .semibold)).padding(.horizontal, 14).padding(
      .vertical, 10
    )
    .foregroundStyle(foreground).background(
      configuration.isPressed ? brand.opacity(0.8) : brand, in: RoundedRectangle(cornerRadius: 7))
  }
}
private struct LogActionButtonStyle: ButtonStyle {
  let destructive: Bool
  @Environment(\.displayScale) private var displayScale

  func makeBody(configuration: Configuration) -> some View {
    configuration.label
      .font(.system(size: 12, weight: .medium))
      .padding(.horizontal, 11)
      .frame(height: 26)
      .foregroundStyle(
        destructive ? Color(red: 0.863, green: 0.149, blue: 0.149) : Color(red: 0.361, green: 0.341, blue: 0.314)
      )
      .background(
        destructive
          ? (configuration.isPressed
            ? Color(red: 0.996, green: 0.886, blue: 0.886)
            : Color(red: 0.996, green: 0.949, blue: 0.949))
          : (configuration.isPressed
            ? foreground.opacity(0.06)
            : .white),
        in: RoundedRectangle(cornerRadius: 6)
      )
      .overlay {
        RoundedRectangle(cornerRadius: 6).stroke(
          destructive
            ? Color(red: 0.863, green: 0.149, blue: 0.149).opacity(0.25)
            : foreground.opacity(0.14),
          lineWidth: 1 / displayScale)
      }
  }
}
private struct AccessActionChip: View {
  enum Style {
    case neutral
    case active
    case ghost
  }

  let label: String
  let style: Style
  let disabled: Bool
  let action: () -> Void
  @State private var hovered = false
  @Environment(\.displayScale) private var displayScale

  var body: some View {
    Button(action: action) {
      Text(label)
        .font(.system(size: 11.5, weight: style == .ghost ? .medium : .semibold))
        .padding(.horizontal, style == .ghost ? 7 : 10)
        .frame(height: style == .ghost ? 22 : 25)
        .foregroundStyle(foregroundColor)
        .background(backgroundColor, in: RoundedRectangle(cornerRadius: 7))
        .overlay {
          if style != .ghost {
            RoundedRectangle(cornerRadius: 7).stroke(borderColor, lineWidth: 1 / displayScale)
          }
        }
    }
    .buttonStyle(.plain)
    .disabled(disabled)
    .opacity(disabled ? 0.5 : 1)
    .onHover { hovered = $0 }
  }

  private var foregroundColor: Color {
    switch style {
    case .active: return Color(red: 0.604, green: 0.302, blue: 0)
    case .neutral: return foreground
    case .ghost: return hovered ? foreground : muted
    }
  }

  private var backgroundColor: Color {
    switch style {
    case .active:
      return Color(red: 1, green: 0.969, blue: 0.929)
    case .neutral:
      return hovered
        ? Color(red: 0.955, green: 0.958, blue: 0.964)
        : Color(red: 0.976, green: 0.980, blue: 0.984)
    case .ghost:
      return hovered ? Color(red: 0.976, green: 0.980, blue: 0.984) : .clear
    }
  }

  private var borderColor: Color {
    switch style {
    case .active: return Color(red: 0.992, green: 0.729, blue: 0.455)
    case .neutral: return foreground.opacity(hovered ? 0.16 : 0.10)
    case .ghost: return .clear
    }
  }
}

private struct GoOnlineButtonStyle: ButtonStyle {
  func makeBody(configuration: Configuration) -> some View {
    configuration.label.font(.system(size: 13, weight: .semibold)).padding(.horizontal, 22).frame(
      height: 40
    )
    .foregroundStyle(foreground).background(
      configuration.isPressed ? brand.opacity(0.8) : brand, in: RoundedRectangle(cornerRadius: 11)
    )
    .shadow(color: brand.opacity(0.4), radius: 9, y: 4)
  }
}
extension View {
  fileprivate func card() -> some View {
    background(.white.opacity(0.9), in: RoundedRectangle(cornerRadius: 9)).overlay {
      RoundedRectangle(cornerRadius: 9).stroke(foreground.opacity(0.08), lineWidth: 1)
    }
  }
  fileprivate func permissionRow() -> some View {
    padding(10).frame(minHeight: 58).background(
      Color(red: 0.977, green: 0.980, blue: 0.984), in: RoundedRectangle(cornerRadius: 7)
    ).overlay { RoundedRectangle(cornerRadius: 7).stroke(foreground.opacity(0.08), lineWidth: 1) }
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
