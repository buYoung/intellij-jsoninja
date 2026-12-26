"""Record and check the exact plugin ZIP passed between validation and publication."""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET
import zipfile

WASM_PATH = "wasm/tree-sitter/tree-sitter.wasm"
ARCHIVE_NAME = "verified-plugin.zip"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def plugin_contents(archive):
    matches = []
    with zipfile.ZipFile(archive) as plugin:
        for name in plugin.namelist():
            if name.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(plugin.read(name))) as jar:
                    if WASM_PATH in jar.namelist():
                        descriptor = ET.fromstring(jar.read("META-INF/plugin.xml"))
                        matches.append((digest(jar.read(WASM_PATH)), descriptor.findtext("version")))
    if len(matches) != 1:
        raise ValueError("Expected one plugin JAR containing the WASM resource")
    return matches[0]


def report_hashes(directory):
    return {str(p.relative_to(directory)): digest(p.read_bytes()) for p in sorted(directory.rglob("*")) if p.is_file()}


DISALLOWED_VERDICT_TERMS = (
    "deprecated",
    "scheduled for removal",
    "internal",
    "incompatible",
    "missing",
    "not dynamic",
    "non-dynamic",
    "structure",
    "override-only",
    "non-extendable",
    "invalid",
)
DISALLOWED_VERIFIER_REPORTS = (
    "compatibility-problems.txt",
    "deprecated-usages.txt",
    "scheduled-for-removal-usages.txt",
    "internal-api-usages.txt",
    "missing-dependencies.txt",
    "not-dynamic-plugin.txt",
    "plugin-structure-warnings.txt",
    "invalid-plugin.txt",
)


def current_verifier_reports(directory, version, targets):
    # Requested IDE versions (e.g. IC-2024.3) and verifier build numbers differ.
    if not targets or len(set(targets)) != len(targets) or set(targets) != {p.name for p in directory.iterdir()}:
        raise ValueError("Verifier target list does not match the build matrix")
    reports = {}
    verdicts = {}
    builds = {}
    for target in targets:
        if not re.fullmatch(r"[A-Z]+-[0-9][0-9A-Za-z.\-]*", target):
            raise ValueError(f"Invalid verification target: {target}")
        matches = list((directory / target).glob("*/plugins/com.livteam.jsoninja/*/verification-verdict.txt"))
        if len(matches) != 1 or matches[0].parent.name != version:
            raise ValueError(f"Expected one verdict for {target} and plugin {version}")
        verdict = matches[0]
        result = verdict.read_text().strip()
        lowered = result.lower()
        disallowed_files = [name for name in DISALLOWED_VERIFIER_REPORTS if (verdict.parent / name).is_file()]
        if (
            not result.startswith("Compatible")
            or any(term in lowered for term in DISALLOWED_VERDICT_TERMS)
            or disallowed_files
        ):
            details = f" ({', '.join(disallowed_files)})" if disallowed_files else ""
            raise ValueError(f"Plugin verification failed: {result}{details}")
        ide_directory = verdict.parents[3]
        if ide_directory.name in verdicts or not ide_directory.name.startswith(target.split("-")[0] + "-"):
            raise ValueError(f"Unexpected or duplicate IDE build for {target}: {ide_directory.name}")
        builds[target] = ide_directory.name
        verdicts[ide_directory.name] = result
        files = [p for p in verdict.parent.rglob("*") if p.is_file()]
        if (ide_directory / "report.html").is_file():
            files.append(ide_directory / "report.html")
        reports.update({str(p.relative_to(directory)): digest(p.read_bytes()) for p in sorted(files)})
    return reports, verdicts, builds


def check_bundle(bundle, commit, tag):
    metadata = json.loads((bundle / "provenance.json").read_text())
    if metadata["archive_name"] != ARCHIVE_NAME:
        raise ValueError("Unexpected publisher archive name")
    if metadata["commit"] != commit or metadata["tag"] != tag:
        raise ValueError("Artifact commit/tag does not match the checked-out release")
    archive = bundle / ARCHIVE_NAME
    if digest(archive.read_bytes()) != metadata["archive_sha256"]:
        raise ValueError("Plugin archive SHA-256 mismatch")
    wasm_hash, version = plugin_contents(archive)
    if wasm_hash != metadata["wasm_sha256"] or wasm_hash != metadata["tested_wasm_sha256"]:
        raise ValueError("Packaged and tested WASM SHA-256 mismatch")
    if version != metadata["version"] or tag and tag != "v" + version:
        raise ValueError("Plugin version/tag mismatch")
    if metadata["verifier_result"] != "passed":
        raise ValueError("Plugin verifier did not pass")
    reports = report_hashes(bundle / "verifier-reports")
    if not reports or reports != metadata["verifier_reports"]:
        raise ValueError("Verifier report SHA-256 mismatch or missing reports")
    _, verdicts, builds = current_verifier_reports(bundle / "verifier-reports", version, metadata["verifier_targets"])
    if verdicts != metadata["verified_ides"] or builds != metadata["verifier_targets"]:
        raise ValueError("Verified IDE builds do not match the provenance record")
    if digest((bundle / "toolchains.txt").read_bytes()) != metadata["toolchains_sha256"]:
        raise ValueError("Toolchain record SHA-256 mismatch")
    return metadata


def create_bundle(args):
    wasm_hash, version = plugin_contents(args.archive)
    if args.prior_bundle:
        metadata = check_bundle(args.prior_bundle, args.commit, args.tag)
        if not args.signed and digest(args.archive.read_bytes()) != metadata["archive_sha256"]:
            raise ValueError("Unsigned archive differs from the original verified bytes")
        tested_hash = metadata["tested_wasm_sha256"]
        toolchains = (args.prior_bundle / "toolchains.txt").read_bytes()
        if args.toolchains:
            toolchains += b"\nFinal archive verification toolchains\n" + args.toolchains.read_bytes()
    else:
        tested_hashes = []
        for path in args.tested_plugin_dir.rglob("*.jar"):
            with zipfile.ZipFile(path) as jar:
                if WASM_PATH in jar.namelist():
                    tested_hashes.append(digest(jar.read(WASM_PATH)))
        if len(tested_hashes) != 1 or tested_hashes[0] != digest(args.wasm.read_bytes()):
            raise ValueError("Test sandbox WASM does not match the built resource")
        tested_hash = tested_hashes[0]
        toolchains = args.toolchains.read_bytes()
        metadata = {
            "commit": args.commit,
            "tag": args.tag,
            "producer_run_id": os.environ.get("GITHUB_RUN_ID", "local"),
            "producer_run_attempt": os.environ.get("GITHUB_RUN_ATTEMPT", "local"),
        }
    if wasm_hash != tested_hash:
        raise ValueError("Selected archive does not contain the tested WASM")
    if args.tag and args.tag != "v" + version:
        raise ValueError("Tag does not match the packaged version")
    targets = args.verifier_ides.read_text().splitlines()
    reports, verdicts, builds = current_verifier_reports(args.verifier_reports, version, targets)
    if args.prior_bundle and builds != metadata["verifier_targets"]:
        raise ValueError("Final archive was not verified against the original IDE builds")
    args.output.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(args.archive, args.output / ARCHIVE_NAME)
    (args.output / "toolchains.txt").write_bytes(toolchains)
    for relative in reports:
        destination = args.output / "verifier-reports" / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(args.verifier_reports / relative, destination)
    metadata.update({
        "version": version,
        "archive_name": ARCHIVE_NAME,
        "producer_archive_name": args.archive.name,
        "signed": args.signed,
        "archive_sha256": digest(args.archive.read_bytes()),
        "wasm_sha256": wasm_hash,
        "tested_wasm_sha256": tested_hash,
        "toolchains_sha256": digest(toolchains),
        "verifier_result": "passed",
        "verified_ides": verdicts,
        "verifier_targets": builds,
        "verifier_reports": reports,
    })
    (args.output / "provenance.json").write_text(json.dumps(metadata, indent=2) + "\n")
    check_bundle(args.output, args.commit, args.tag)
    print(json.dumps(metadata, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("create", "check"):
        command = commands.add_parser(name)
        command.add_argument("--commit", required=True)
        command.add_argument("--tag", default="")
        if name == "check":
            command.add_argument("--bundle", type=Path, required=True)
        else:
            command.add_argument("--archive", type=Path, required=True)
            command.add_argument("--output", type=Path, required=True)
            command.add_argument("--verifier-reports", type=Path, required=True)
            command.add_argument("--verifier-ides", type=Path, required=True)
            command.add_argument("--signed", action="store_true")
            command.add_argument("--prior-bundle", type=Path)
            command.add_argument("--tested-plugin-dir", type=Path)
            command.add_argument("--wasm", type=Path)
            command.add_argument("--toolchains", type=Path)
    args = parser.parse_args()
    if args.command == "check":
        check_bundle(args.bundle, args.commit, args.tag)
        print("Verified archive, source identity, WASM, toolchains, and verifier reports")
    else:
        if not args.prior_bundle and not all((args.tested_plugin_dir, args.wasm, args.toolchains)):
            parser.error("create requires --prior-bundle or --tested-plugin-dir, --wasm, and --toolchains")
        create_bundle(args)


if __name__ == "__main__":
    main()
