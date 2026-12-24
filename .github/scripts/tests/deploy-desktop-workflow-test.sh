#!/usr/bin/env bash
set -euo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
# Check the artifact trust boundary and release order after the native migration.
ruby - "$repo_root" <<'RUBY'
require "yaml"
require "tmpdir"
require "open3"
require "json"
require "fileutils"
require "digest"
root = ARGV[0]
workflow = YAML.safe_load(File.read("#{root}/.github/workflows/desktop.yml"), aliases: true)
events = workflow.fetch(true) # Ruby YAML 1.1 parses the "on" key as true.
%w[pull_request merge_group].each do |event|
  raise "Desktop must report on all #{event} revisions" if (events.fetch(event) || {}).keys.any? { |key| key.start_with?("paths") }
end
desktop = workflow.fetch("jobs")
release = YAML.safe_load(File.read("#{root}/.github/workflows/release-please.yml"), aliases: true).fetch("jobs")
deploy = desktop.fetch("deploy-desktop")
package_steps = desktop.fetch("package-macos").fetch("steps")
preview_url_step = package_steps.find { |step| step["id"] == "preview" }
raise "Desktop previews must use the public gateway domain" unless preview_url_step.fetch("env").fetch("APP_PREVIEW_DOMAIN") == '${{ vars.CF_PAGES_PREVIEW_DOMAIN }}'
Dir.mktmpdir("desktop-preview-url") do |dir|
  output_file = "#{dir}/outputs"
  File.write(output_file, "")
  command = preview_url_step.fetch("run").gsub('${{ github.event.pull_request.number }}', "47222")
  output, status = Open3.capture2e(
    {"APP_PREVIEW_DOMAIN" => "omby.ai", "GITHUB_OUTPUT" => output_file},
    "bash", "-e", "-c", command, chdir: root)
  raise "Desktop preview URL resolution failed: #{output}" unless status.success?
  raise "Desktop preview resolved another origin" unless File.read(output_file) == "url=https://pr-47222-app.omby.ai\n"
end
preview_build = package_steps.find { |step| step["name"] == "Build isolated preview app" }
raise "Desktop build must consume its resolved public preview" unless preview_build.fetch("env").fetch("OKOU_DESKTOP_PLATFORM_URL") == '${{ steps.preview.outputs.url }}'
# Evaluate the actual job and preview conditions, including Actions' default success().
evaluate = lambda do |condition, event, mode, succeeded = true|
  expression = condition.strip.delete_prefix('${{').delete_suffix('}}')
    .gsub("github.event_name", "event")
    .gsub("needs.detect.outputs.mode", "mode")
    .gsub("always()", "true")
  default_success = succeeded || condition.match?(/\b(?:always|cancelled|success|failure)\(/)
  default_success && eval(expression, binding)
end
gate = desktop.fetch("ci-gate-desktop")
gate_steps = gate.fetch("steps")
validation = gate_steps.find { |step| step.fetch("env", {}).key?("MODE") }
%w[detect test-native package-macos deploy-desktop].each do |job|
  raise "missing gate input #{job}" unless gate.fetch("needs").include?(job)
end
raise "gate must report failures and unexpected skips" unless evaluate.call(gate.fetch("if"), "merge_group", "", false)
%w[pull_request merge_group push workflow_dispatch].product(%w[check skip release] + [""]).each do |event, mode|
  {"test-native" => mode == "check", "package-macos" => mode == "check",
   "deploy-desktop" => event == "merge_group" && mode == "release"}.each do |job, expected|
    producer = desktop.fetch(job)
    raise "missing selection for #{job}" unless producer.fetch("needs") == "detect"
    selected = evaluate.call(producer.fetch("if"), event, mode)
    raise "unexpected #{job} for #{event}/#{mode}" unless selected == expected
    raise "#{job} started after failed detection" if evaluate.call(producer.fetch("if"), event, mode, false)
  end
end
download = gate_steps.find { |step| step.fetch("uses", "").start_with?("actions/download-artifact@") }
raise "native packages must follow passing native checks" unless gate_steps.index(validation) < gate_steps.index(download)
preview = gate_steps.find { |step| step["name"] == "Upload preview artifact" }
staging = desktop.fetch("package-macos").fetch("steps").find { |step| step["name"] == "Stage preview package" }
raise "preview publication must follow its handoff" unless gate_steps.index(download) < gate_steps.index(preview)
%w[pull_request push workflow_dispatch merge_group].product(%w[check skip release]).each do |event, mode|
  [staging, download, preview].each do |step|
    # The staging step lives inside the selected package job.
    next if step == staging && mode != "check"
    expected = event == "pull_request" && mode == "check"
    selected = evaluate.call(step.fetch("if", "true"), event, mode)
    raise "unexpected artifact transfer for #{event}/#{mode}: #{step.fetch('name')}" unless selected == expected
    raise "artifact transfer after failure" if evaluate.call(step.fetch("if", "true"), event, mode, false)
  end
end
raise "preview staging must expire after one day" unless staging.fetch("with").fetch("retention-days") == 1
raise "preview must expire after seven days" unless preview.fetch("with").fetch("retention-days") == 7
preview_paths = ["desktop/out/Okou Dev-*.zip", "desktop/out/Okou Dev-darwin-arm64/dSYMs"]
[staging, preview].each do |step|
  raise "preview handoff must contain the installable ZIP and symbols" unless step.fetch("with").fetch("path").lines.map(&:strip) == preview_paths
end
verify = lambda do |mode, results, expected|
  values = results.transform_keys { |job| "needs.#{job}.result" }
  values["needs.detect.outputs.mode"] = mode
  env = validation.fetch("env").transform_values do |value|
    values.fetch(value.delete_prefix('${{').delete_suffix('}}').strip)
  end
  output, status = Open3.capture2e(env, "bash", "-c", validation.fetch("run"), chdir: root)
  raise "unexpected gate result for #{mode}/#{results}: #{output}" unless status.success? == expected
end
{"check" => %w[test-native package-macos], "release" => %w[deploy-desktop], "skip" => []}.each do |mode, selected|
  results = {"detect" => "success"}
  %w[test-native package-macos deploy-desktop].each do |job|
    results[job] = selected.include?(job) ? "success" : "skipped"
  end
  verify.call(mode, results, true)
  verify.call("", results, false)
  results.each do |job, expected|
    (%w[success failure cancelled skipped] - [expected]).each do |result|
      verify.call(mode, results.merge(job => result), false)
    end
  end
end
detect = desktop.fetch("detect")
detect_run = detect.fetch("steps").find { |step| step["id"] == "select" }.fetch("run")
sparse_paths = detect.fetch("steps").find { |step| step.fetch("uses", "").start_with?("actions/checkout@") }
  .fetch("with").fetch("sparse-checkout").lines.map(&:strip).reject(&:empty?)
Dir.mktmpdir("desktop-version-inputs") do |dir|
  origin = "#{dir}/origin"
  Dir.mkdir(origin)
  git = lambda do |*args|
    output, status = Open3.capture2e("git", *args, chdir: origin)
    raise "fixture Git command failed: #{args}: #{output}" unless status.success?
    output.strip
  end
  git.call("init", "--quiet")
  git.call("config", "maintenance.auto", "false")
  git.call("config", "uploadpack.allowFilter", "true")
  git.call("config", "user.email", "test@example.com")
  git.call("config", "user.name", "Test")
  FileUtils.mkdir_p("#{origin}/.github/scripts/release")
  FileUtils.cp("#{root}/.github/scripts/release/resolve-desktop-version-change.sh",
    "#{origin}/.github/scripts/release/resolve-desktop-version-change.sh")
  FileUtils.mkdir_p("#{origin}/.github/scripts/checks")
  %w[classify-native-changes.sh changed-base-ref.sh].each do |file|
    FileUtils.cp("#{root}/.github/scripts/checks/#{file}", "#{origin}/.github/scripts/checks/")
  end
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "before version file")
  missing_version = git.call("rev-parse", "HEAD")
  Dir.mkdir("#{origin}/desktop")
  version_file = "#{origin}/desktop/version.txt"
  File.write(version_file, "1.2.3\n")
  File.write("#{origin}/desktop/package-input", "Desktop packaging input\n")
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "base version")
  base = git.call("rev-parse", "HEAD")
  File.write(version_file, "1.3.0\n")
  git.call("commit", "--quiet", "-am", "intermediate version change")
  File.write("#{origin}/README.md", "unrelated head change\n")
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "changed head")
  git.call("branch", "changed")
  File.write(version_file, "1.2.3\n")
  git.call("commit", "--quiet", "-am", "restore base version")
  git.call("branch", "unchanged")

  {
    "api" => "turbo/apps/api/src/route.ts",
    "android" => "android/app/Main.kt",
    "ios-app" => "ios/Okou/App.swift",
    "ios-docs" => "docs/ios/ios-testing.md",
    "shared-cache" => "ios/scripts/build-cache.py",
    "desktop-change" => "desktop/scripts/build.py",
    "extension-change" => "turbo/apps/desktop-browser-extension/src/worker.js",
    "workflow-change" => ".github/workflows/release-please.yml",
    "artifact-change" => ".github/scripts/artifacts/build-okou-desktop-artifact.sh"
  }.each do |branch, path|
    git.call("switch", "--quiet", "-c", branch, base)
    FileUtils.mkdir_p(File.dirname("#{origin}/#{path}"))
    File.write("#{origin}/#{path}", "changed\n")
    git.call("add", path)
    git.call("commit", "--quiet", "-m", branch)
  end
  git.call("switch", "--quiet", "-c", "mixed", "desktop-change")
  git.call("cherry-pick", "ios-app")
  git.call("switch", "--quiet", "-c", "desktop-delete", base)
  git.call("rm", "desktop/package-input")
  git.call("commit", "--quiet", "-m", "remove a Desktop packaging input")

  [
    ["changed", base, "true", "1.3.0", "true", false],
    ["unchanged", base, "false", "1.2.3", "false", true, "false"],
    ["api", base, "false", "1.2.3", "false", false, "false"],
    ["android", base, "false", "1.2.3", "false", false, "false"],
    ["ios-app", base, "false", "1.2.3", "false", false, "false"],
    ["ios-docs", base, "false", "1.2.3", "false", false, "false"],
    ["shared-cache", base, "false", "1.2.3", "false", false],
    ["mixed", base, "false", "1.2.3", "true", false],
    ["desktop-change", base, "false", "1.2.3", "true", false],
    ["extension-change", base, "false", "1.2.3", "true", false],
    ["workflow-change", base, "false", "1.2.3", "true", false],
    ["artifact-change", base, "false", "1.2.3", "true", false],
    ["desktop-delete", base, "false", "1.2.3", "true", false],
    ["changed", "0" * 40, nil, nil, nil, false],
    ["changed", missing_version, nil, nil, nil, false],
    ["changed", "invalid", nil, nil, nil, false]
  ].each_with_index do |(branch, supplied_base, changed, version, dmg_inputs_changed, already_fetched, desktop_needed), index|
    checkout = "#{dir}/checkout-#{index}"
    git.call("clone", "--quiet", "--no-checkout", "--depth=1", "--filter=blob:none",
      "--branch", branch, "file://#{origin}", checkout)
    git.call("-C", checkout, "config", "maintenance.auto", "false")
    git.call("-C", checkout, "sparse-checkout", "set", "--no-cone", *sparse_paths)
    git.call("-C", checkout, "checkout", "--quiet", branch)
    head = git.call("-C", checkout, "rev-parse", "HEAD")
    raise "fixture must begin with only the shallow head" unless git.call("-C", checkout, "rev-list", "--count", "HEAD") == "1"
    if already_fetched
      git.call("-C", checkout, "fetch", "--no-tags", "--depth=1", "--filter=blob:none", "origin", base)
    end
    output_file = "#{dir}/output-#{index}"
    File.write(output_file, "")
    output, status = Open3.capture2e(
      {"GITHUB_EVENT_NAME" => "merge_group", "BASE_SHA" => supplied_base, "GITHUB_SHA" => head, "GITHUB_OUTPUT" => output_file},
      "bash", "-c", detect_run, chdir: checkout)
    if changed
      raise "shallow version detection failed: #{output}" unless status.success?
      mode = desktop_needed == "false" ? "skip" : "check"
      expected = ""
      if changed == "true"
        mode = "release"
        expected << "version=#{version}\n"
      end
      expected << "dmg_inputs_changed=#{dmg_inputs_changed}\nmode=#{mode}\n"
      raise "wrong Desktop comparison outputs for #{branch}: #{File.read(output_file)}" unless File.read(output_file) == expected
      raise "version detection fetched intervening history" unless git.call("-C", checkout, "rev-list", "--count", base, head) == "2"
    else
      raise "invalid version input succeeded: #{supplied_base}" if status.success?
      raise "failed version detection published outputs" unless File.read(output_file).empty?
    end
  end

  git.call("switch", "--quiet", "-c", "pr-merge", "desktop-change")
  git.call("merge", "--no-ff", "api", "-m", "synthetic merge")
  [
    ["pull_request", "pr-merge", "feature", "skip"],
    ["pull_request", "desktop-change", "feature", "check"],
    ["pull_request", "desktop-change", "release-please-imitation", "check"],
    ["pull_request", "desktop-change", "release-please--branches--main", "skip"],
    ["push", "mixed", "", "check"],
    ["push", "api", "", "skip"],
    ["workflow_dispatch", "api", "", "check"]
  ].each_with_index do |(event, branch, head_ref, mode), index|
    checkout = "#{dir}/event-#{index}"
    git.call("clone", "--quiet", "--no-checkout", "--depth=2", "--filter=blob:none",
      "--branch", branch, "file://#{origin}", checkout)
    git.call("-C", checkout, "sparse-checkout", "set", "--no-cone", *sparse_paths)
    git.call("-C", checkout, "checkout", "--quiet", branch)
    output_file = "#{dir}/selection-#{index}"
    env = {
      "GITHUB_EVENT_NAME" => event, "GITHUB_HEAD_REF" => head_ref, "GITHUB_REF" => "refs/pull/1/merge",
      "EVENT_NAME" => nil, "CHECKOUT_REF" => nil, "GITHUB_REPOSITORY" => "test/repo", "PR_HEAD_REPO" => "test/repo",
      "GITHUB_SHA" => git.call("-C", checkout, "rev-parse", "HEAD"), "BASE_SHA" => base,
      "PULL_REQUEST_BASE_SHA" => base, "GITHUB_OUTPUT" => output_file
    }
    output, status = Open3.capture2e(env, "bash", "-c", detect_run, chdir: checkout)
    raise "wrong selection for #{event}/#{branch}: #{output}" unless status.success? && File.read(output_file) == "mode=#{mode}\n"
  end
end
symbol_step = desktop.fetch("test-native").fetch("steps").find { |step| step["name"] == "Test native debug symbol pipeline" }
{"false" => ["DebugSymbolsTests"], "true" => [], "" => []}.each do |dmg_inputs_changed, selectors|
  # Observe the unittest selection without running native commands on Linux.
  invocation = "python3() { printf '%s\n' \"$@\"; }\n#{symbol_step.fetch('run')}"
  output, status = Open3.capture2e(
    {"DMG_INPUTS_CHANGED" => dmg_inputs_changed}, "bash", "-c", invocation, chdir: root)
  expected = ["desktop/scripts/debug_symbols_test.py", *selectors]
  raise "wrong symbol suite for DMG inputs #{dmg_inputs_changed.inspect}: #{output}" unless status.success? && output.lines.map(&:chomp) == expected
end
raise "canonical artifacts must remain merge-group only" unless deploy.fetch("if").include?("github.event_name == 'merge_group'")
raise "artifact construction must not require production approval" if deploy.key?("environment")
steps = deploy.fetch("steps")
# Run the release step with native tools stubbed at the process boundary.
# The Okou Node build must finish before packaging, and every failure must block R2.
build = steps.find { |step| step["name"] == "Test and build canonical Desktop app" }
tools = <<~'SH'
  check() { echo "call:$1"; [[ "$FAIL" != "$1" ]]; }
  swift() { check swift; }
  rustup() { check rustup; }
  cargo() { check cargo; }
  python3() { check "$1"; }
SH
tests = %w[swift desktop/scripts/debug_symbols_test.py]
build_chain = %w[rustup cargo desktop/scripts/build.py]
["none", *tests, *build_chain].each do |failure|
  output, errors, status = Open3.capture3({"FAIL" => failure}, "bash", "-c", tools + build.fetch("run"))
  raise "incorrect release gate for #{failure}: #{output}#{errors}" unless status.success? == (failure == "none")
  calls = output.scan(/^call:(.+)$/).flatten
  expected = build_chain.take_while { |tool| tool != failure }
  expected << failure if build_chain.include?(failure)
  raise "missing Desktop tests: #{output}" unless (calls & tests).sort == tests.sort
  raise "incorrect build order for #{failure}: #{output}" unless calls - tests == expected
end
resolve = steps.find { |step| step["id"] == "artifact" }.fetch("run")
raise "artifact must use checked-out SHA" unless resolve.include?("resolve-build-commit-sha.sh") && resolve.include?("okou-desktop/$sha")
upload = steps.find { |step| step["name"] == "Upload canonical Desktop artifact" }.fetch("run")
raise "ready must be published after archive" unless upload.index("ready.json") > upload.index("okou-app.tar.gz")
raise "ready must include the matching symbols" unless upload.index("ready.json") > upload.index("okou-dsyms.tar.gz")
raise "ready publication must be immutable" unless upload.include?('--if-none-match "*"')
promote = release.fetch("promote-desktop-release")
raise "signing requires production approval" unless promote.fetch("environment") == "production"
raise "signer must preserve Developer ID" unless promote.fetch("env").fetch("OKOU_DESKTOP_SIGNING_IDENTITY") == "Developer ID Application: Max & Zoe, Inc. (C5UWSXYB67)"
steps = promote.fetch("steps")
fetch = steps.find { |step| step["id"] == "desktop-app" }
raise "promotion must address exact release SHA" unless fetch.fetch("env").fetch("ARTIFACT_SHA") == '${{ needs.release-please.outputs.release_target }}'
raise "promotion must verify artifact" unless fetch.fetch("run").include?("verify-okou-desktop-artifact.sh")
raise "promotion must fetch and verify canonical symbols" unless fetch.fetch("run").include?("okou-dsyms.tar.gz") && fetch.fetch("run").include?("debug_symbols.py")
sign = steps.find { |step| step["id"] == "desktop-artifacts" }
raise "promotion must sign the downloaded app without rebuild" unless sign.fetch("run").include?("--app") && sign.fetch("run").include?("--package --notarize")
raise "profile must come from the production signing step" unless sign.fetch("env").fetch("MACOS_PROVISIONING_PROFILE_BASE64") == '${{ secrets.MACOS_PROVISIONING_PROFILE_BASE64 }}'
raise "signing inputs must be provided together" unless sign.fetch("env").keys.sort == %w[MACOS_PROVISIONING_PROFILE_BASE64 OKOU_DESKTOP_NOTARIZE_API_ISSUER OKOU_DESKTOP_NOTARIZE_API_KEY_ID OKOU_DESKTOP_NOTARIZE_API_KEY_PATH]
verify = steps.find { |step| step["name"] == "Verify signed and notarized macOS artifacts" }.fetch("run")
raise "installation must test mounted app" unless verify.include?('"$mount/Okou.app" --verify-only')
symbols = steps.find { |step| step["name"] == "Verify published Desktop UUIDs and upload dSYMs to Sentry" }
raise "symbol upload must use actual published ZIP and DMG" unless symbols.fetch("run").include?("gh release download") && symbols.fetch("run").include?("--zip") && symbols.fetch("run").include?("--dmg") && symbols.fetch("run").include?("--upload")
raise "symbol upload must follow asset publication" unless steps.index(symbols) > steps.index(steps.find { |step| step["name"] == "Upload Desktop artifacts to GitHub Releases" })
raise "native symbols must target Desktop" unless promote.fetch("env").fetch("SENTRY_PROJECT") == "desktop"
# Existing readiness must never convert missing symbols into a rebuild of a
# published SHA. Execute the real reuse step and artifact reader against R2.
existing = deploy.fetch("steps").find { |step| step["id"] == "existing" }.fetch("run")
Dir.mktmpdir("desktop-artifact-reuse") do |dir|
  bin = "#{dir}/bin"
  Dir.mkdir(bin)
  File.write("#{bin}/aws", <<~'SH')
    #!/usr/bin/env bash
    set -euo pipefail
    if [[ "$1 $2" == "s3api head-object" ]]; then
      if [[ "$MOCK_READY" == "false" ]]; then
        echo '404 Not Found' >&2
        exit 255
      fi
    elif [[ "$1 $2" == "s3 cp" ]]; then
      cp "$MOCK_ARTIFACT/${3##*/}" "$4"
    else
      echo 'Unexpected R2 mutation' >&2
      exit 99
    fi
  SH
  File.chmod(0755, "#{bin}/aws")
  app = "#{dir}/package/Okou.app"
  FileUtils.mkdir_p(app)
  FileUtils.mkdir_p("#{dir}/package/dSYMs/Okou.app.dSYM")
  artifact = "#{dir}/artifact"
  target = "a" * 40
  output, status = Open3.capture2e("bash", "#{root}/.github/scripts/artifacts/build-okou-desktop-artifact.sh", target, "1.2.3", app, artifact)
  raise "fixture artifact failed: #{output}" unless status.success?
  [["false", true, "exists=false\n"], ["true", true, "exists=true\n"], ["true", false, ""]].each do |ready, complete, expected|
    FileUtils.rm_f("#{artifact}/okou-dsyms.tar.gz") unless complete
    output_file = "#{dir}/output"
    File.write(output_file, "")
    env = {"PATH" => "#{bin}:#{ENV.fetch('PATH')}", "ARTIFACT_PREFIX" => "okou-desktop/#{target}",
      "ARTIFACT_SHA" => target, "DESKTOP_VERSION" => "1.2.3", "AWS_ACCESS_KEY_ID" => "test",
      "AWS_SECRET_ACCESS_KEY" => "test", "R2_ACCOUNT_ID" => "test", "R2_BUCKET_NAME" => "test",
      "GITHUB_OUTPUT" => output_file, "MOCK_ARTIFACT" => artifact, "MOCK_READY" => ready,
      "OKOU_DESKTOP_ARTIFACT_FETCH_RETRY_DELAY_SECONDS" => "0"}
    output, status = Open3.capture2e(env, "bash", "-c", existing, chdir: root)
    raise "unexpected artifact reuse result: #{output}" unless status.success? == complete
    raise "invalid artifact was selected for rebuild/reuse" unless File.read(output_file) == expected
  end
end
# Exercise both extension assets with a local release and no GitHub credentials.
extension = release.fetch("publish-desktop-browser-extension")
attach = extension.fetch("steps").find { |step| step["name"] == "Attach the Desktop and Web Store ZIPs to the extension release" }.fetch("run")
Dir.mktmpdir("extension-release") do |dir|
  dist = "#{dir}/turbo/apps/desktop-browser-extension/dist"
  FileUtils.mkdir_p(dist)
  Dir.mkdir("#{dir}/remote")
  desktop = "desktop-browser-extension-0.2.1.zip"
  store = "okou-chrome-webstore-0.2.1.zip"
  File.write("#{dist}/#{desktop}", "Desktop bytes")
  File.write("#{dist}/#{store}", "Web Store bytes")
  mock = <<~'SH'
    gh() {
      case "$1 $2" in
        "api repos/owner/repo/commits/desktop-browser-extension-v0.2.1") echo "$MOCK_SHA" ;;
        "release view") ls -1 remote ;;
        "release upload") basename "$4" >> calls; cp "$4" remote/ ;;
        "release download") cat "remote/$5" ;;
        *) return 99 ;;
      esac
    }
  SH
  env = {"EXTENSION_VERSION" => "0.2.1", "EXTENSION_TAG" => "desktop-browser-extension-v0.2.1",
    "RELEASE_TARGET" => "a" * 40, "MOCK_SHA" => "a" * 40, "GITHUB_REPOSITORY" => "owner/repo"}
  run = lambda do |overrides, expected|
    output, status = Open3.capture2e(env.merge(overrides), "bash", "-c", mock + attach, chdir: dir)
    raise "Unexpected extension upload result: #{output}" unless status.success? == expected
  end
  run.call({"MOCK_SHA" => "b" * 40}, false)
  run.call({"EXTENSION_TAG" => "desktop-browser-extension-v0.2.0"}, false)
  raise "Uploaded before checking the tag" if File.exist?("#{dir}/calls")
  run.call({}, true)
  run.call({}, true)
  [desktop, store].each do |asset|
    raise "Incorrect extension asset" unless FileUtils.compare_file("#{dist}/#{asset}", "#{dir}/remote/#{asset}")
    File.write("#{dir}/remote/#{asset}", "different bytes")
    run.call({}, false)
    FileUtils.cp("#{dist}/#{asset}", "#{dir}/remote/#{asset}")
  end
  raise "Extension release assets must be immutable" unless File.readlines("#{dir}/calls", chomp: true).sort == [desktop, store]
end
# Run the actual promotion step against the external GitHub CLI boundary.
# A retry preserves signed assets already published and fills partial uploads.
publish_artifacts = steps.find { |step| step["name"] == "Upload Desktop artifacts to GitHub Releases" }.fetch("run")
Dir.mktmpdir("desktop-publish-contract") do |dir|
  bin = "#{dir}/bin"
  Dir.mkdir(bin)
  File.write("#{bin}/gh", <<~'SH')
    #!/usr/bin/env bash
    set -euo pipefail
    case "$1 $2" in
      "release view")
        if [[ "$*" == *"--json targetCommitish"* ]]; then
          printf '%s\n' "$MOCK_RELEASE_TARGET"
        elif [[ "$*" == *"--json assets"* ]]; then
          printf '%s\n' "$MOCK_RELEASE_ASSETS"
        else
          [ "$MOCK_RELEASE_EXISTS" = 1 ]
        fi
        ;;
      "release create") printf 'create\n' >> "$MOCK_PUBLISH_LOG" ;;
      "release upload")
        [[ "$*" != *"--clobber"* ]] || exit 99
        printf 'upload %s\n' "$(basename "$4")" >> "$MOCK_PUBLISH_LOG"
        ;;
      *) exit 98 ;;
    esac
  SH
  File.chmod(0755, "#{bin}/gh")
  target = "a" * 40
  zip = "Okou-darwin-arm64-0.53.0.zip"
  dmg = "Okou-darwin-arm64-0.53.0.dmg"
  script = publish_artifacts
    .gsub('${{ github.repository }}', 'okou-ai/okou')
    .gsub('${{ steps.desktop-artifacts.outputs.okou_zip_path }}', "#{dir}/#{zip}")
    .gsub('${{ steps.desktop-artifacts.outputs.okou_dmg_path }}', "#{dir}/#{dmg}")
  [["0", "", ["create", "upload #{zip}", "upload #{dmg}"]],
   ["1", "#{zip}\n#{dmg}", []],
   ["1", zip, ["upload #{dmg}"]]].each do |exists, assets, expected|
    log = "#{dir}/calls"
    File.write(log, "")
    env = {"PATH" => "#{bin}:#{ENV.fetch('PATH')}", "RELEASE_TARGET" => target,
      "OKOU_RELEASE_TAG" => "okou-desktop-v0.53.0", "DESKTOP_VERSION" => "0.53.0",
      "MOCK_RELEASE_TARGET" => target, "MOCK_RELEASE_EXISTS" => exists,
      "MOCK_RELEASE_ASSETS" => assets, "MOCK_PUBLISH_LOG" => log}
    output, status = Open3.capture2e(env, "bash", "-c", script)
    raise "Desktop publication failed: #{output}" unless status.success?
    raise "Desktop rerun replaced a published asset" unless File.readlines(log, chomp: true) == expected
  end
  log = "#{dir}/calls"
  File.write(log, "")
  output, status = Open3.capture2e({"PATH" => "#{bin}:#{ENV.fetch('PATH')}",
    "RELEASE_TARGET" => target, "OKOU_RELEASE_TAG" => "okou-desktop-v0.53.0",
    "MOCK_RELEASE_TARGET" => "b" * 40, "MOCK_RELEASE_EXISTS" => "1",
    "MOCK_RELEASE_ASSETS" => "", "MOCK_PUBLISH_LOG" => log}, "bash", "-c", script)
  raise "Mismatched Desktop target must stop before upload" if status.success? || !File.read(log).empty?
end
publish = release.fetch("publish-desktop-update-manifest")
raise "feed must wait for notarized release assets" unless publish.fetch("needs").include?("promote-desktop-release") && publish.fetch("if").include?("needs.promote-desktop-release.result == 'success'")
raise "feed must wait for the API appcast deployment" unless publish.fetch("needs").include?("promote-api-production") && publish.fetch("if").include?("needs.promote-api-production.result == 'success'")
condition = publish.fetch("if")
evaluate_publication = lambda do |created, desktop_result, api_result, ancestors, cancelled|
  expression = condition.strip.delete_prefix('${{').delete_suffix('}}')
    .gsub("needs.release-please.outputs.desktop_release_created", created.inspect)
    .gsub("needs.promote-desktop-release.result", desktop_result.inspect)
    .gsub("needs.promote-api-production.result", api_result.inspect)
    .gsub("always()", "true").gsub("cancelled()", cancelled.inspect)
  # Actions injects success() when no status function overrides it, including
  # skipped transitive Runner dependencies in an API + Desktop release.
  default_success = condition.match?(/\b(?:always|cancelled|success|failure)\(/) || ancestors.all? { |result| result == "success" }
  default_success && eval(expression, binding)
end
[
  ["true", "success", "success", ["success"], false, true],
  ["true", "success", "success", ["success", "skipped"], false, true],
  ["true", "success", "success", ["success"], true, false],
  ["false", "success", "success", ["success"], false, false],
  ["true", "failure", "success", ["failure"], false, false],
  ["true", "success", "failure", ["failure"], false, false],
  ["true", "skipped", "success", ["skipped"], false, false],
  ["true", "success", "skipped", ["skipped"], false, false]
].each do |created, desktop_result, api_result, ancestors, cancelled, expected|
  raise "unexpected manifest publication selection" unless evaluate_publication.call(created, desktop_result, api_result, ancestors, cancelled) == expected
end
raise "normal publication must reuse the recovery workflow" unless publish.fetch("uses") == "./.github/workflows/desktop-update-manifest.yml"
raise "publication must verify the source workflow run" unless publish.fetch("with").fetch("release_run_id") == '${{ github.run_id }}'
manifest_workflow = YAML.safe_load(File.read("#{root}/.github/workflows/desktop-update-manifest.yml"), aliases: true)
publish = manifest_workflow.fetch("jobs").fetch("publish")
raise "publication requires production approval" unless publish.fetch("environment") == "production"
raise "publication must use trusted main workflow definitions" unless publish.fetch("if") == "github.ref == 'refs/heads/main'"
source = publish.fetch("steps").find { |step| step["id"] == "source" }.fetch("run")
Dir.mktmpdir("desktop-manifest-source") do |dir|
  bin = "#{dir}/bin"
  Dir.mkdir(bin)
  File.write("#{bin}/gh", <<~'SH')
    #!/usr/bin/env bash
    set -euo pipefail
    case "$*" in
      *"--json targetCommitish,assets"*) printf '%s\n' "$MOCK_DESKTOP_RELEASE" ;;
      "release download "*)
        for ext in zip dmg; do
          name="Okou-darwin-arm64-$DESKTOP_VERSION.$ext"
          printf '%s' "$name" > "$name"
        done ;;
      *"/jobs?"*) cat "$MOCK_SOURCE_JOBS" ;;
      *"/compare/"*) printf '%s\n' "$MOCK_MERGE_BASE" ;;
      *"/contents/desktop/version.txt?"*) printf '%s\n' '0.54.6' | base64 ;;
      *"/git/ref/tags/desktop-v"*) printf '{"object":{"type":"commit","sha":"%s"}}\n' "$MOCK_COMPONENT_TARGET" ;;
      *"/actions/runs/123") cat "$MOCK_SOURCE_RUN" ;;
      *) echo 'Unexpected GitHub operation' >&2; exit 99 ;;
    esac
  SH
  File.chmod(0755, "#{bin}/gh")
  target = "a" * 40
  run = {"path" => ".github/workflows/release-please.yml", "event" => "push", "head_branch" => "main", "head_sha" => target, "conclusion" => "success"}
  jobs = %w[release-please promote-desktop-release promote-api-production].map { |name| {"name" => name, "conclusion" => "success"} }
  # A release commit can be followed by another merge in the same push. A
  # failed overall run can still have successfully promoted Desktop and API.
  cases = [[run, jobs, true], [run.merge("conclusion" => nil), jobs, true],
    [run.merge("head_sha" => "b" * 40), jobs, true],
    [run.merge("head_sha" => "b" * 40, "conclusion" => "failure"), jobs, true],
    [run.merge("path" => ".github/workflows/desktop.yml"), jobs, false],
    [run.merge("head_branch" => "feature"), jobs, false],
    [run.merge("event" => "pull_request"), jobs, false],
    [run.merge("head_sha" => "main"), jobs, false],
    [run.merge("conclusion" => "cancelled"), jobs, false],
    [run, jobs[0..1], false]]
  %w[failure cancelled skipped].each do |result|
    [1, 2].each do |index|
      cases << [run.merge("conclusion" => "failure"), jobs.each_with_index.map { |job, i| i == index ? job.merge("conclusion" => result) : job }, false]
    end
  end
  cases.each do |source_run, source_jobs, expected|
    File.write("#{dir}/run.json", JSON.generate(source_run))
    File.write("#{dir}/jobs.jsonl", source_jobs.map { |job| JSON.generate(job) }.join("\n"))
    output_file = "#{dir}/outputs"
    File.write(output_file, "")
    env = {"PATH" => "#{bin}:#{ENV.fetch('PATH')}", "GITHUB_REPOSITORY" => "okou-ai/okou", "RELEASE_RUN_ID" => "123",
      "RELEASE_TARGET" => target, "MOCK_MERGE_BASE" => target, "MOCK_COMPONENT_TARGET" => target,
      "GITHUB_OUTPUT" => output_file, "MOCK_SOURCE_RUN" => "#{dir}/run.json", "MOCK_SOURCE_JOBS" => "#{dir}/jobs.jsonl"}
    output, status = Open3.capture2e(env, "bash", "-c", source)
    raise "unexpected source release acceptance: #{output}" unless status.success? == expected
    expected_output = expected ? "sha=#{target}\nversion=0.54.6\n" : ""
    raise "unverified source SHA escaped" unless File.read(output_file) == expected_output
  end
  File.write("#{dir}/run.json", JSON.generate(run.merge("head_sha" => "b" * 40, "conclusion" => "failure")))
  File.write("#{dir}/jobs.jsonl", jobs.map { |job| JSON.generate(job) }.join("\n"))
  [{"MOCK_MERGE_BASE" => "c" * 40}, {"MOCK_COMPONENT_TARGET" => "b" * 40}].each do |mismatch|
    output_file = "#{dir}/outputs"
    File.write(output_file, "")
    env = {"PATH" => "#{bin}:#{ENV.fetch('PATH')}", "GITHUB_REPOSITORY" => "okou-ai/okou", "RELEASE_RUN_ID" => "123",
      "RELEASE_TARGET" => target, "MOCK_MERGE_BASE" => target, "MOCK_COMPONENT_TARGET" => target,
      "GITHUB_OUTPUT" => output_file, "MOCK_SOURCE_RUN" => "#{dir}/run.json", "MOCK_SOURCE_JOBS" => "#{dir}/jobs.jsonl"}.merge(mismatch)
    output, status = Open3.capture2e(env, "bash", "-c", source)
    raise "Unrelated release target must not be published: #{output}" if status.success? || !File.read(output_file).empty?
  end
  identity = publish.fetch("steps").find { |step| step["name"] == "Resolve Desktop release identity" }.fetch("run")
  Dir.mkdir("#{dir}/desktop")
  ["0.54.6", "0.54.5"].each do |version|
    File.write("#{dir}/desktop/version.txt", "#{version}\n")
    env_file = "#{dir}/env"
    File.write(env_file, "")
    output, status = Open3.capture2e({"EXPECTED_VERSION" => "0.54.6", "GITHUB_ENV" => env_file}, "bash", "-c", identity, chdir: dir)
    expected = version == "0.54.6"
    raise "unexpected checked-out release identity: #{output}" unless status.success? == expected
    expected_env = expected ? "DESKTOP_VERSION=0.54.6\nOKOU_RELEASE_TAG=okou-desktop-v0.54.6\n" : ""
    raise "wrong Desktop version escaped" unless File.read(env_file) == expected_env
  end
  assets = publish.fetch("steps").find { |step| step["name"] == "Verify Desktop release assets" }.fetch("run")
  zip = "Okou-darwin-arm64-0.54.6.zip"
  dmg = "Okou-darwin-arm64-0.54.6.dmg"
  [[target, [zip, dmg], true], ["b" * 40, [zip, dmg], false],
    [target, [zip], false], [target, [dmg], false], [target, [zip, dmg], false, :corrupt]].each do |asset_target, names, expected, mode|
    metadata = names.map { |name| {name: name, digest: "sha256:#{Digest::SHA256.hexdigest(name)}"} }
    metadata.last[:digest] = metadata.first[:digest] if mode == :corrupt
    env = {"PATH" => "#{bin}:#{ENV.fetch('PATH')}", "GITHUB_REPOSITORY" => "okou-ai/okou",
      "RELEASE_TARGET" => target, "DESKTOP_VERSION" => "0.54.6", "OKOU_RELEASE_TAG" => "okou-desktop-v0.54.6",
      "RUNNER_TEMP" => Dir.mktmpdir("runner", dir),
      "MOCK_DESKTOP_RELEASE" => JSON.generate(targetCommitish: asset_target, assets: metadata)}
    output, status = Open3.capture2e(env, "bash", "-c", assets)
    raise "unexpected Desktop asset acceptance: #{output}" unless status.success? == expected
  end
end
publication = publish.fetch("steps").find { |step| step["name"] == "Publish Desktop update manifest to R2" }
raise "R2 publication must retain the verified release identity" unless publication.fetch("env").fetch("PUBLICATION_SHA") == '${{ steps.source.outputs.sha }}'
raise "R2 publication must use the static bucket" unless publication.fetch("env").fetch("R2_BUCKET_NAME") == '${{ vars.R2_STATIC_BUCKET_NAME }}'
Dir.mktmpdir("desktop-cdn") do |dir|
  manifest = "#{dir}/desktop-updates/okou/manifest.json"
  FileUtils.mkdir_p(File.dirname(manifest))
  previous = JSON.generate(schemaVersion: 1, product: "okou", channels: {stable: {latest: "0.54.5"}}, releases: {})
  File.write(manifest, previous)
  FileUtils.mkdir_p("#{dir}/desktop-assets")
  base = "Okou-darwin-arm64-0.54.6"
  %w[zip dmg].each { |ext| File.write("#{dir}/desktop-assets/#{base}.#{ext}", ext) }
  File.write("#{dir}/aws", <<~'SH')
    #!/usr/bin/env bash
    set -eu
    operation=$2
    shift 2
    while (( $# )); do
      case "$1" in
        --key) key=$2; shift 2 ;;
        --body) body=$2; shift 2 ;;
        --if-none-match) exclusive=$2; shift 2 ;;
        --no-cli-pager) shift ;;
        --*) shift 2 ;;
        *) destination=$1; shift ;;
      esac
    done
    object="$RUNNER_TEMP/$key"
    case "$operation" in
      get-object) cp "$object" "$destination"; echo '{"ETag":"test"}' ;;
      put-object)
        if [[ "${exclusive:-}" == '*' && -e "$object" ]]; then exit 1; fi
        mkdir -p "$(dirname "$object")"
        cp "$body" "$object" ;;
      *) exit 1 ;;
    esac
  SH
  File.write("#{dir}/curl", <<~'SH')
    #!/usr/bin/env bash
    set -eu
    while [[ "$1" != -o ]]; do shift; done
    url="${!#}"
    cp "$RUNNER_TEMP/${url#https://static.okou.io/}" "$2"
    if [[ "$url" == *.dmg ]]; then
      if [[ "$MODE" == redirect ]]; then echo 302; exit; fi
      if [[ "$MODE" == corrupt ]]; then echo bad > "$2"; fi
    fi
    echo 200
  SH
  File.chmod(0755, "#{dir}/aws", "#{dir}/curl")
  dmg = "#{dir}/desktop-updates/okou/releases/#{base}.dmg"
  %w[redirect corrupt conflict success].each do |mode|
    File.write(dmg, "other release") if mode == "conflict"
    env = {"PATH" => "#{dir}:#{ENV.fetch('PATH')}", "RUNNER_TEMP" => dir, "MODE" => mode,
      "AWS_ACCESS_KEY_ID" => "test", "AWS_SECRET_ACCESS_KEY" => "test",
      "R2_ACCOUNT_ID" => "test", "R2_BUCKET_NAME" => "test", "PUBLICATION_SHA" => "a" * 40, "DESKTOP_VERSION" => "0.54.6"}
    output, status = Open3.capture2e(env, "bash", "-c", publication.fetch("run"), chdir: root)
    if mode == "success"
      raise "Desktop publication failed: #{output}" unless status.success?
      published = JSON.parse(File.read(manifest))
      raise "wrong stable version" unless published.dig("channels", "stable", "latest") == "0.54.6"
      url = published.dig("releases", "0.54.6", "platforms", "darwin", "arm64", "url")
      raise "wrong Sparkle URL" unless url == "https://static.okou.io/desktop-updates/okou/releases/#{base}.zip"
    elsif status.success? || File.read(manifest) != previous
      raise "published before verifying the CDN pair: #{mode}"
    end
    if mode == "conflict"
      raise "overwrote immutable DMG" unless File.read(dmg) == "other release"
      File.write(dmg, "dmg")
    end
  end
end
RUBY
node --test "$repo_root/.github/scripts/tests/desktop-release-manifest-test.mjs"
echo "native Desktop workflow tests passed"
