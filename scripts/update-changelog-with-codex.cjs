#!/usr/bin/env node

const { execFileSync, spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const rootDirectory = path.resolve(__dirname, "..");
const changelogPath = path.join(rootDirectory, "CHANGELOG.md");
const propertiesPath = path.join(rootDirectory, "gradle.properties");
const versionPattern = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;

function runGit(argumentsList, cwd = rootDirectory) {
  return execFileSync("git", argumentsList, {
    cwd,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).trimEnd();
}

function getCommitSummary(baseTag) {
  const ref = `refs/tags/${baseTag}`;
  runGit(["merge-base", "--is-ancestor", ref, "HEAD"]);
  return runGit([
    "log",
    "--no-merges",
    "--name-status",
    "--pretty=format:commit %h %s",
    `${ref}..HEAD`,
    "--",
    ".",
    ":!CHANGELOG.md",
  ]);
}

function getChangelogReference(changelog) {
  const sectionMatches = [...changelog.matchAll(/^## \[[^\]]+\].*$/gm)];

  if (sectionMatches.length === 0) {
    return changelog.slice(0, 4000);
  }

  const referenceEndIndex = sectionMatches[3]?.index ?? Math.min(changelog.length, 5000);
  return changelog.slice(0, referenceEndIndex).trim();
}

function buildPrompt(baseTag, releaseVersion, commitSummary, changelogReference) {
  return [
    "Update only CHANGELOG.md for JSONinja.",
    "",
    "Goal:",
    "- Write a user-facing changelog entry that makes a product user immediately understand what was added, changed, or fixed.",
    "- Do not describe implementation work. Explain the visible behavior or workflow impact.",
    "- If there are no user-facing changes, leave CHANGELOG.md exactly unchanged.",
    "",
    "Editing constraints:",
    '- Modify only the section below "## [Unreleased]".',
    "- Do not create a versioned release section.",
    "- Do not move existing release sections.",
    "- Preserve the existing Keep a Changelog style.",
    '- Use category headings such as "### Added", "### Changed", and "### Fixed" only when the commits support them.',
    "- If an existing Unreleased bullet already describes the same change, refine it instead of duplicating it.",
    "- Do not edit code, release configuration, package metadata, or any file other than CHANGELOG.md.",
    "- Do not run tests, linting, or formatting commands.",
    "- Do not add a placeholder, summary, or note saying there are no user-facing changes.",
    "",
    "Writing rules:",
    "- Skip release automation, version bumps, dependency updates, CI changes, tests, formatting, refactoring, and internal cleanup when they do not change the product behavior users experience.",
    "- Do not include source file paths, package names, class names, function names, commit hashes, branch names, or test/build details.",
    "- Do not mention refactoring, presenter/service internals, dependency changes, or implementation mechanics unless they directly changed user-visible behavior.",
    '- Prefer the existing pattern: "- **Feature Area**: Clear user-facing sentence."',
    '- Each bullet must answer either "what can users do now?", "what behaves differently?", or "what problem is fixed?".',
    "- Avoid vague wording such as \"improved\", \"updated\", or \"fixed issues\" unless the concrete user-visible result is stated.",
    "- Keep nested bullets only when a feature has multiple user-visible capabilities.",
    "- Use English because the existing changelog is written in English.",
    "",
    `Base release tag: ${baseTag}`,
    `Release version: ${releaseVersion}`,
    "",
    "Existing changelog style reference:",
    changelogReference,
    "",
    "Commits after the base release tag:",
    "Use these commits and changed paths only as evidence. Do not copy technical file names or code identifiers into the changelog.",
    commitSummary,
    "",
  ].join("\n");
}

function unreleasedSection(changelog) {
  const headers = [...changelog.matchAll(/^## .+$/gm)];
  if (headers[0]?.[0].trimEnd() !== "## [Unreleased]") {
    throw new Error("Missing Unreleased section in CHANGELOG.md.");
  }
  const start = headers[0].index + headers[0][0].length;
  const end = headers[1]?.index ?? changelog.length;
  return { prefix: changelog.slice(0, start), body: changelog.slice(start, end), suffix: changelog.slice(end) };
}

function validateChangelog(previous, next) {
  const before = unreleasedSection(previous);
  const after = unreleasedSection(next);
  if (before.prefix !== after.prefix || before.suffix !== after.suffix || (before.body.trim() && !after.body.trim())) {
    throw new Error("Codex must only update the Unreleased section.");
  }

  const placeholder = /^(?:[-*] )?(?:\*\*[^*]+\*\*:? )?(?:no user[- ](?:facing|visible) changes(?: in this release)?|behaves? as before)\.?$/i;
  const entries = (body) => body.split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !line.startsWith("### "));
  const oldEntries = entries(before.body);
  const newEntries = entries(after.body);
  const withoutNotes = (lines) => lines.filter((line) => !placeholder.test(line)).join("\n");
  const newContent = withoutNotes(newEntries);
  if (!newContent || (newEntries.length > oldEntries.length && withoutNotes(oldEntries) === newContent)) {
    return previous;
  }
  return next;
}

function getCodexExecHelp(cwd) {
  const result = spawnSync("codex", ["exec", "--help"], {
    cwd,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });

  if (result.error) {
    throw result.error;
  }

  if (result.status !== 0) {
    throw new Error("Failed to read codex exec options.");
  }
  return `${result.stdout || ""}\n${result.stderr || ""}`;
}

function buildCodexArguments(cwd) {
  const helpText = getCodexExecHelp(cwd);
  const argumentsList = ["exec", "-C", cwd];

  if (helpText.includes("--sandbox")) {
    argumentsList.push("--sandbox", "workspace-write");
  }

  if (helpText.includes("--ask-for-approval")) {
    argumentsList.push("--ask-for-approval", "never");
  } else if (!helpText.includes("--sandbox") && helpText.includes("--full-auto")) {
    argumentsList.push("--full-auto");
  }

  argumentsList.push("-");
  return argumentsList;
}

function generateChangelog(previous, prompt) {
  // Give Codex an isolated Git workspace, never the release checkout or its index.
  const cwd = fs.mkdtempSync(path.join(os.tmpdir(), "jsoninja-changelog-"));
  try {
    runGit(["init", "--quiet"], cwd);
    const draft = path.join(cwd, "CHANGELOG.md");
    fs.writeFileSync(draft, previous);
    const status = () => runGit(["status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignored"], cwd);
    const initialStatus = status();
    execFileSync("codex", buildCodexArguments(cwd), {
      cwd,
      input: prompt,
      stdio: ["pipe", "inherit", "inherit"],
    });
    if (status() !== initialStatus || !fs.lstatSync(draft).isFile()) {
      throw new Error("Codex changed unexpected files or staged changes.");
    }
    return validateChangelog(previous, fs.readFileSync(draft, "utf8"));
  } finally {
    fs.rmSync(cwd, { recursive: true, force: true });
  }
}

function assertReleaseCheckout() {
  const unexpected = runGit([
    "status", "--porcelain=v1", "--no-renames", "--untracked-files=all",
    "--", ".", ":!CHANGELOG.md", ":!gradle.properties",
  ]);
  if (unexpected) {
    throw new Error(`Unexpected changes in the release checkout:\n${unexpected}`);
  }
}

function applyUpdates(updates) {
  const changes = updates.filter(({ before, after }) => before !== after);
  if (!changes.length) return;

  // Prepare both files on the checkout's filesystem before replacing either one.
  const temp = fs.mkdtempSync(path.join(rootDirectory, ".jsoninja-release-"));
  const modified = [];
  try {
    for (const { file, after } of changes) {
      fs.writeFileSync(path.join(temp, path.basename(file)), after, { mode: fs.statSync(file).mode });
    }
    for (const update of changes) {
      const { file, before } = update;
      if (fs.readFileSync(file, "utf8") !== before) throw new Error(`${file} changed during generation.`);
      fs.renameSync(path.join(temp, path.basename(file)), file);
      modified.push(update);
    }
  } catch (error) {
    for (const { file, before } of modified) fs.writeFileSync(file, before);
    throw error;
  } finally {
    fs.rmSync(temp, { recursive: true, force: true });
  }
}

function main() {
  const args = process.argv.slice(2);
  const release = args[0] === "--release";
  const releaseVersion = release ? args[1] : undefined;
  if (release ? args.length !== 2 || !versionPattern.test(releaseVersion) : args.length > 1) {
    throw new Error("Usage: pnpm changelog [base-tag] or pnpm changelog --release <version>");
  }
  const baseTag = (!release && args[0]) || runGit(["describe", "--tags", "--abbrev=0", "--match", "v[0-9]*"]);
  if (!baseTag.startsWith("v") || !versionPattern.test(baseTag.slice(1))) {
    throw new Error(`Invalid base release tag: ${baseTag}`);
  }
  const summary = getCommitSummary(baseTag);
  const previous = fs.readFileSync(changelogPath, "utf8");
  const { suffix } = unreleasedSection(previous);
  if (!suffix.startsWith(`## [${baseTag.slice(1)}]`)) {
    console.warn(`Check CHANGELOG.md: the latest recorded release does not match ${baseTag}.`);
  }
  const updates = [];
  if (release) {
    const before = fs.readFileSync(propertiesPath, "utf8");
    const key = /^pluginVersion=.*$/gm;
    if (before.match(key)?.length !== 1) throw new Error("Expected one pluginVersion in gradle.properties.");
    const after = before.replace(key, `pluginVersion=${releaseVersion}`);
    if (after !== before) updates.push({ file: propertiesPath, before, after });
  }
  if (summary) {
    const prompt = buildPrompt(baseTag, releaseVersion || "Unreleased", summary, getChangelogReference(previous));
    updates.unshift({ file: changelogPath, before: previous, after: generateChangelog(previous, prompt) });
  } else {
    console.log(`No commits found after ${baseTag}.`);
  }
  if (release) assertReleaseCheckout();
  applyUpdates(updates);
}

main();
