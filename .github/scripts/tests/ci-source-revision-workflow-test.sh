#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

ruby -ryaml -ropen3 -rtmpdir -rfileutils - "$repo_root" <<'RUBY'
repo_root = ARGV.fetch(0)
turbo = YAML.load_file(File.join(repo_root, ".github/workflows/turbo.yml"))
jobs = turbo.fetch("jobs")
event_source = "${{ github.sha }}"

e2e_jobs = jobs.keys.select { |name| name.start_with?("cli-e2e-") }
raise "missing CLI E2E source consumers" if e2e_jobs.empty?
(%w[lint-eslint lint-eslint-api lint-eslint-app lint-db-dependencies deploy-api prepare-cli deploy-app] + e2e_jobs).each do |name|
  checkouts = jobs.fetch(name).fetch("steps").select do |step|
    step.fetch("uses", "").start_with?("actions/checkout@")
  end
  unless checkouts.length == 1 && checkouts.first.dig("with", "ref") == event_source
    raise "#{name} must build/test the captured event source, not the PR head or a mutable ref"
  end
end

app = jobs.fetch("deploy-app")
artifact_step = app.fetch("steps").find { |step| step["id"] == "artifact" }
raise "missing App artifact source output" unless artifact_step

def run!(command, directory, environment = {})
  stdout, stderr, status = Open3.capture3(environment, *command, chdir: directory)
  raise "#{command.first} failed: #{stderr}" unless status.success?
  stdout.strip
end

def action_outputs(script, directory, environment, output_path)
  File.write(output_path, "")
  run!(["bash", "-euo", "pipefail", "-c", script], directory, environment.merge("GITHUB_OUTPUT" => output_path))
  File.readlines(output_path, chomp: true).to_h { |line| line.split("=", 2) }
end

Dir.mktmpdir("ci-source-revision-") do |fixture|
  checkout = File.join(fixture, "checkout")
  FileUtils.mkdir_p(File.join(checkout, ".github/scripts"))
  FileUtils.cp(File.join(repo_root, ".github/scripts/resolve-build-commit-sha.sh"), File.join(checkout, ".github/scripts"))
  environment = {
    "GIT_DIR" => nil, "GIT_WORK_TREE" => nil, "GIT_INDEX_FILE" => nil, "GIT_COMMON_DIR" => nil,
    "GIT_CONFIG_GLOBAL" => "/dev/null", "GIT_CONFIG_NOSYSTEM" => "1",
    "GIT_CEILING_DIRECTORIES" => fixture, "GITHUB_WORKSPACE" => checkout
  }
  git = lambda do |*args|
    run!(["git", "-c", "user.name=CI fixture", "-c", "user.email=ci-fixture@example.invalid",
      "-c", "core.hooksPath=/dev/null", *args], checkout, environment)
  end
  git.call("init", "--quiet", "--initial-branch=main")
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "base")
  event_base = git.call("rev-parse", "HEAD")
  git.call("checkout", "--quiet", "-b", "fixture-pr")
  File.write(File.join(checkout, "pr.txt"), "PR source\n")
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "PR head")
  pr_head = git.call("rev-parse", "HEAD")
  git.call("checkout", "--quiet", "main")
  File.write(File.join(checkout, "main.txt"), "main integration\n")
  git.call("add", ".")
  git.call("commit", "--quiet", "-m", "main before capture")
  tested_base = git.call("rev-parse", "HEAD")
  git.call("merge", "--quiet", "--no-ff", "fixture-pr", "-m", "captured PR merge")
  merge_sha = git.call("rev-parse", "HEAD")
  git.call("commit", "--quiet", "--allow-empty", "-m", "main advances after capture")
  later_main = git.call("rev-parse", "HEAD")
  git.call("checkout", "--quiet", "-b", "fixture-merge-group", merge_sha)
  git.call("commit", "--quiet", "--allow-empty", "-m", "captured merge group")
  queue_sha = git.call("rev-parse", "HEAD")
  unless [pr_head, merge_sha, later_main, queue_sha].uniq.length == 4
    raise "fixture must distinguish PR head, captured merge, advancing main, and merge group"
  end

  # Run the inventory step at its checkout depth. Record the available commit
  # handed to each policy without installing the Turbo workspace in this job.
  steps = jobs.fetch("lint-db-dependencies").fetch("steps")
  depth = steps.find { |s| s.fetch("uses", "").start_with?("actions/checkout@") }.dig("with", "fetch-depth")
  inventory = steps.find { |s| s.key?("run") }
  probe = <<~'BASH'
    pnpm() {
      git cat-file -e "$2^{commit}"
      echo "$1 $2" >> "$GITHUB_WORKSPACE/policy-bases"
    }
  BASH
  check_inventory = lambda do |event, sha, head, expected|
    repo = Dir.mktmpdir("inventory-", fixture)
    git.call("init", "--quiet", repo)
    git.call("-C", repo, "remote", "add", "origin", checkout)
    git.call("-C", repo, "fetch", "--quiet", "--depth=#{depth}", "origin", sha)
    git.call("-C", repo, "checkout", "--quiet", "--detach", "FETCH_HEAD")
    directory = File.join(repo, inventory.fetch("working-directory"))
    FileUtils.mkdir_p(directory)
    inputs = {
      "${{ github.event.pull_request.head.sha }}" => head,
      "${{ github.event.pull_request.base.sha }}" => event == "pull_request" ? event_base : "",
      "${{ github.event.merge_group.base_sha }}" => event == "merge_group" ? tested_base : ""
    }
    env = inventory.fetch("env").transform_values { |value| inputs.fetch(value) }
    env.merge!("GITHUB_EVENT_NAME" => event, "GITHUB_SHA" => sha, "GITHUB_WORKSPACE" => repo)
    _, stderr, status = Open3.capture3(environment.merge(env),
      "bash", "-eo", "pipefail", "-c", probe + inventory.fetch("run"), chdir: directory)
    bases = File.join(repo, "policy-bases")
    if expected
      raise "#{event} inventory step failed: #{stderr}" unless status.success?
      checks = %w[lint:transactions lint:storage lint:wait-until].map { |cmd| "#{cmd} #{expected}" }
      actual = File.readlines(bases, chomp: true)
      raise "#{event} expected base #{expected}, got #{actual}" unless actual.sort == checks.sort
    elsif status.success? || File.exist?(bases) || stderr.empty?
      raise "unverified PR merge must fail before checking inventories"
    end
  end
  check_inventory.call("pull_request", merge_sha, pr_head, tested_base)
  check_inventory.call("pull_request", merge_sha, later_main, nil)
  check_inventory.call("pull_request", pr_head, pr_head, nil)
  # The merge group includes another entry between the base and its head.
  check_inventory.call("merge_group", queue_sha, "", tested_base)

  {"pull_request" => merge_sha, "merge_group" => queue_sha, "push" => later_main}.each do |event, sha|
    git.call("checkout", "--quiet", "--detach", sha)
    action_env = environment.merge("GITHUB_EVENT_NAME" => event, "GITHUB_SHA" => sha)
    artifact = action_outputs(artifact_step.fetch("run"), checkout, action_env, File.join(fixture, "artifact outputs"))
    unless artifact.fetch("sha") == sha && artifact.fetch("prefix") == "okou-app/#{sha}"
      raise "#{event} artifact outputs must identify the actual captured checkout"
    end
  end

  # Artifact identity follows the checkout, not an unrelated driver revision.
  git.call("checkout", "--quiet", "--detach", merge_sha)
  artifact = action_outputs(artifact_step.fetch("run"), checkout, environment.merge("GITHUB_SHA" => later_main),
    File.join(fixture, "different driver outputs"))
  unless artifact.fetch("sha") == merge_sha && artifact.fetch("prefix") == "okou-app/#{merge_sha}"
    raise "artifact source must not be replaced with the driver SHA"
  end

  # Valid driver identity is not a fallback for a missing Git checkout.
  missing_checkout = File.join(fixture, "missing-checkout")
  FileUtils.mkdir_p(File.join(missing_checkout, ".github/scripts"))
  FileUtils.cp(File.join(repo_root, ".github/scripts/resolve-build-commit-sha.sh"), File.join(missing_checkout, ".github/scripts"))
  output_path = File.join(fixture, "invalid outputs")
  File.write(output_path, "")
  _, _, status = Open3.capture3(environment.merge("GITHUB_SHA" => later_main, "GITHUB_OUTPUT" => output_path),
    "bash", "-euo", "pipefail", "-c", artifact_step.fetch("run"), chdir: missing_checkout)
  unless !status.success? && File.read(output_path).empty?
    raise "missing checkout must fail before exposing an artifact source; no driver/branch fallback"
  end
end
puts "ci-source-revision-workflow-test: ok"
RUBY
