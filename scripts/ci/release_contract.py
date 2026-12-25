#!/usr/bin/env python3
"""Fail-closed release contract validator for GitHub tag releases.

Stdlib-only. Verifies that a candidate release run is triggered by an annotated
strict semantic-version tag pointing to a commit on ``origin/main`` whose
``build.gradle.kts`` version and ``CHANGELOG.md`` dated release notes agree.
"""

from __future__ import annotations

import argparse
from collections.abc import Mapping
import datetime as dt
import os
from pathlib import Path
import re
import subprocess
import sys

SEMVER_TAG_RE = re.compile(r"^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
SHA_RE = re.compile(r"^[0-9a-f]{40}$")
GRADLE_VERSION_RE = re.compile(r'^version\s*=\s*"([^"]+)"\s*$', re.MULTILINE)
LEVEL2_HEADING_RE = re.compile(r"^##\s+")
MARKDOWN_HEADING_RE = re.compile(r"^#{1,6}\s+")
REFERENCE_LINK_RE = re.compile(r"^\[[^\]]+\]:\s+\S+")
HTML_COMMENT_RE = re.compile(r"^<!--.*-->$")


class ReleaseContractError(Exception):
    """Raised when any release contract invariant fails."""


def _run_git(repo_root: Path, *args: str) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(
            ["git", *args],
            cwd=repo_root,
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise ReleaseContractError(f"git command failed ({' '.join(args)}): {exc}") from None


def _git_stdout(repo_root: Path, *args: str, error_message: str) -> str:
    result = _run_git(repo_root, *args)
    if result.returncode != 0:
        raise ReleaseContractError(error_message)
    return result.stdout.strip()


def validate_gradle_version(repo_root: Path, expected_version: str) -> None:
    gradle_path = repo_root / "build.gradle.kts"
    if not gradle_path.is_file():
        raise ReleaseContractError("build.gradle.kts is missing")
    content = gradle_path.read_text(encoding="utf-8")
    matches = GRADLE_VERSION_RE.findall(content)
    if len(matches) != 1:
        raise ReleaseContractError(
            f"build.gradle.kts must declare exactly one top-level version = \"...\" (found {len(matches)})"
        )
    actual_version = matches[0]
    if actual_version != expected_version:
        raise ReleaseContractError(
            f"build.gradle.kts version '{actual_version}' does not match release tag version '{expected_version}'"
        )


def validate_changelog(repo_root: Path, expected_version: str) -> str:
    changelog_path = repo_root / "CHANGELOG.md"
    if not changelog_path.is_file():
        raise ReleaseContractError("CHANGELOG.md is missing")
    lines = changelog_path.read_text(encoding="utf-8").splitlines()
    heading_re = re.compile(
        rf"^## \[{re.escape(expected_version)}\] - (\d{{4}}-\d{{2}}-\d{{2}})\s*$"
    )
    matched_indices: list[tuple[int, str]] = []
    for index, line in enumerate(lines):
        match = heading_re.match(line)
        if match:
            matched_indices.append((index, match.group(1)))

    if len(matched_indices) != 1:
        raise ReleaseContractError(
            f"CHANGELOG.md must contain exactly one dated heading "
            f"'## [{expected_version}] - YYYY-MM-DD' (found {len(matched_indices)})"
        )

    heading_index, date_text = matched_indices[0]
    try:
        dt.date.fromisoformat(date_text)
    except ValueError:
        raise ReleaseContractError(
            f"CHANGELOG.md heading for '{expected_version}' has invalid ISO date '{date_text}'"
        ) from None

    body_lines: list[str] = []
    for line in lines[heading_index + 1 :]:
        if LEVEL2_HEADING_RE.match(line):
            break
        body_lines.append(line)

    note_lines = [
        stripped
        for raw in body_lines
        if (stripped := raw.strip())
        and not MARKDOWN_HEADING_RE.match(stripped)
        and not REFERENCE_LINK_RE.match(stripped)
        and not HTML_COMMENT_RE.match(stripped)
    ]
    if not note_lines:
        raise ReleaseContractError(
            f"CHANGELOG.md section '## [{expected_version}] - {date_text}' must contain non-empty release notes"
        )
    return date_text


def validate_release(repo_root: Path, env: Mapping[str, str]) -> dict[str, str]:
    ref_type = env.get("GITHUB_REF_TYPE", "")
    if ref_type != "tag":
        raise ReleaseContractError(f"GITHUB_REF_TYPE must be 'tag' (got {ref_type!r})")

    tag = env.get("GITHUB_REF_NAME", "")
    if not SEMVER_TAG_RE.fullmatch(tag):
        raise ReleaseContractError(
            f"GITHUB_REF_NAME '{tag}' must strictly match ^v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$"
        )
    version = tag[1:]

    github_ref = env.get("GITHUB_REF", "")
    if github_ref and github_ref != f"refs/tags/{tag}":
        raise ReleaseContractError(
            f"GITHUB_REF '{github_ref}' does not match expected 'refs/tags/{tag}'"
        )

    sha = env.get("GITHUB_SHA", "")
    if not SHA_RE.fullmatch(sha):
        raise ReleaseContractError("GITHUB_SHA must be a 40-character lowercase hex commit SHA")

    head_sha = _git_stdout(
        repo_root,
        "rev-parse",
        "--verify",
        "HEAD^{commit}",
        error_message="Unable to resolve HEAD commit in checkout",
    )
    if head_sha != sha:
        raise ReleaseContractError(f"Checked-out HEAD '{head_sha}' does not match GITHUB_SHA '{sha}'")

    tag_ref = f"refs/tags/{tag}"
    tag_object_type = _git_stdout(
        repo_root,
        "cat-file",
        "-t",
        tag_ref,
        error_message=f"Git tag '{tag_ref}' is missing from local repository",
    )
    if tag_object_type != "tag":
        raise ReleaseContractError(
            f"Release tag '{tag}' must be an annotated tag object (got git object type '{tag_object_type}')"
        )

    peeled_commit = _git_stdout(
        repo_root,
        "rev-parse",
        "--verify",
        f"{tag_ref}^{{commit}}",
        error_message=f"Annotated tag '{tag}' does not peel to a commit object",
    )
    if peeled_commit != sha:
        raise ReleaseContractError(
            f"Annotated tag '{tag}' peels to commit '{peeled_commit}', not GITHUB_SHA '{sha}'"
        )

    _git_stdout(
        repo_root,
        "rev-parse",
        "--verify",
        "refs/remotes/origin/main^{commit}",
        error_message="refs/remotes/origin/main is missing; fetch origin/main before validating",
    )
    ancestry = _run_git(repo_root, "merge-base", "--is-ancestor", sha, "refs/remotes/origin/main")
    if ancestry.returncode != 0:
        raise ReleaseContractError(
            f"Release commit '{sha}' is not an ancestor of refs/remotes/origin/main"
        )

    validate_gradle_version(repo_root, version)
    release_date = validate_changelog(repo_root, version)
    return {"tag": tag, "version": version, "sha": sha, "date": release_date}


def main(argv: list[str] | None = None, env: Mapping[str, str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate Kira backend release tag contract.")
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Path to the repository checkout root.",
    )
    args = parser.parse_args(argv)
    effective_env = os.environ if env is None else env
    try:
        verified = validate_release(args.repo_root, effective_env)
    except ReleaseContractError as exc:
        print(f"Release contract FAILED: {exc}", file=sys.stderr)
        return 1
    print(
        f"Release contract verified: tag={verified['tag']} version={verified['version']} "
        f"date={verified['date']} sha={verified['sha']}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
