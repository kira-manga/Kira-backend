"""Offline stdlib tests for scripts/ci/release_contract.py and .github/workflows/release.yml."""

from __future__ import annotations

import contextlib
import io
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

import release_contract

ROOT = Path(__file__).resolve().parents[2]
RELEASE_WORKFLOW = ROOT / ".github" / "workflows" / "release.yml"


def _git(cwd: Path, *args: str) -> str:
    env = {
        **os.environ,
        "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_CONFIG_SYSTEM": os.devnull,
        "GIT_AUTHOR_NAME": "Release Test",
        "GIT_AUTHOR_EMAIL": "release-test@kira.invalid",
        "GIT_COMMITTER_NAME": "Release Test",
        "GIT_COMMITTER_EMAIL": "release-test@kira.invalid",
    }
    proc = subprocess.run(
        ["git", "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false", *args],
        cwd=cwd,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError(f"git {' '.join(args)} failed: {proc.stderr or proc.stdout}")
    return proc.stdout.strip()


def _create_repo_fixture(
    root: Path,
    *,
    gradle_version: str = "1.0.0",
    changelog: str | None = None,
) -> tuple[Path, Path, str]:
    origin = root / "origin.git"
    work = root / "work"
    origin.mkdir()
    work.mkdir()
    _git(origin, "init", "--bare", "--initial-branch=main")
    _git(work, "init", "--initial-branch=main")
    _git(work, "remote", "add", "origin", str(origin))

    (work / "build.gradle.kts").write_text(
        f'group = "me.manga.kira"\nversion = "{gradle_version}"\n',
        encoding="utf-8",
    )
    default_changelog = (
        "# Changelog\n\n"
        "## [Unreleased]\n\n"
        f"## [{gradle_version}] - 2026-07-19\n\n"
        "### Added\n\n"
        "- Initial release notes.\n\n"
        f"[{gradle_version}]: https://github.com/kira-manga/Kira-backend/releases/tag/v{gradle_version}\n"
    )
    (work / "CHANGELOG.md").write_text(
        default_changelog if changelog is None else changelog,
        encoding="utf-8",
    )
    _git(work, "add", "build.gradle.kts", "CHANGELOG.md")
    _git(work, "commit", "-m", "Release candidate commit")
    _git(work, "push", "-u", "origin", "main")
    _git(work, "fetch", "--no-tags", "origin", "+refs/heads/main:refs/remotes/origin/main")
    sha = _git(work, "rev-parse", "HEAD")
    return origin, work, sha


def _extract_top_level_block(lines: list[str], key: str) -> list[str]:
    prefix = f"{key}:"
    start = None
    for idx, line in enumerate(lines):
        if line.startswith(prefix):
            start = idx + 1
            break
    if start is None:
        return []
    block: list[str] = []
    for line in lines[start:]:
        if line and not line.startswith(" ") and not line.startswith("#"):
            break
        block.append(line)
    return block


def _extract_job_blocks(lines: list[str]) -> dict[str, list[str]]:
    jobs_lines = _extract_top_level_block(lines, "jobs")
    jobs: dict[str, list[str]] = {}
    current_job: str | None = None
    for line in jobs_lines:
        match = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if match:
            current_job = match.group(1)
            jobs[current_job] = []
        elif current_job is not None:
            jobs[current_job].append(line)
    return jobs


def _extract_mapping_under(lines: list[str], key: str, indent: int) -> dict[str, str]:
    header = " " * indent + f"{key}:"
    child_prefix = " " * (indent + 2)
    result: dict[str, str] = {}
    in_block = False
    for line in lines:
        if not in_block:
            if line.rstrip() == header:
                in_block = True
            continue
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if not line.startswith(child_prefix):
            break
        entry = line[len(child_prefix) :].strip()
        if ":" in entry:
            k, v = entry.split(":", 1)
            result[k.strip()] = v.strip()
    return result


class ReleaseContractTests(unittest.TestCase):
    def test_valid_annotated_semver_tag_on_main_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(Path(tmp), gradle_version="1.2.3")
            _git(work, "tag", "-a", "v1.2.3", "-m", "Release 1.2.3")
            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v1.2.3",
                "GITHUB_REF": "refs/tags/v1.2.3",
                "GITHUB_SHA": sha,
            }
            verified = release_contract.validate_release(work, env)
            self.assertEqual(
                verified,
                {"tag": "v1.2.3", "version": "1.2.3", "sha": sha, "date": "2026-07-19"},
            )

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                exit_code = release_contract.main(["--repo-root", str(work)], env=env)
            self.assertEqual(exit_code, 0)
            self.assertIn("Release contract verified", stdout.getvalue())
            self.assertEqual(stderr.getvalue(), "")

    def test_valid_annotated_tag_on_ancestor_of_main_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, release_sha = _create_repo_fixture(Path(tmp), gradle_version="1.0.0")
            _git(work, "tag", "-a", "v1.0.0", "-m", "Release 1.0.0")
            (work / "README.md").write_text("later commit on main\n", encoding="utf-8")
            _git(work, "add", "README.md")
            _git(work, "commit", "-m", "Post-release main commit")
            _git(work, "push", "origin", "main")
            _git(work, "fetch", "--no-tags", "origin", "+refs/heads/main:refs/remotes/origin/main")
            _git(work, "checkout", "--detach", release_sha)

            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v1.0.0",
                "GITHUB_REF": "refs/tags/v1.0.0",
                "GITHUB_SHA": release_sha,
            }
            verified = release_contract.validate_release(work, env)
            self.assertEqual(verified["sha"], release_sha)

    def test_non_tag_ref_type_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(Path(tmp))
            _git(work, "tag", "-a", "v1.0.0", "-m", "Release 1.0.0")
            env = {
                "GITHUB_REF_TYPE": "branch",
                "GITHUB_REF_NAME": "v1.0.0",
                "GITHUB_SHA": sha,
            }
            with self.assertRaisesRegex(release_contract.ReleaseContractError, "GITHUB_REF_TYPE"):
                release_contract.validate_release(work, env)

    def test_invalid_semver_tags_rejected(self) -> None:
        invalid_tags = [
            "v1.0.0-rc1",
            "v01.0.0",
            "v1.02.0",
            "v1.0.03",
            "vfoo.bar.baz",
            "1.0.0",
            "v1.0",
            "v1.0.0+build1",
            "",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(Path(tmp))
            for bad_tag in invalid_tags:
                with self.subTest(tag=bad_tag):
                    env = {
                        "GITHUB_REF_TYPE": "tag",
                        "GITHUB_REF_NAME": bad_tag,
                        "GITHUB_SHA": sha,
                    }
                    with self.assertRaisesRegex(
                        release_contract.ReleaseContractError, "GITHUB_REF_NAME"
                    ):
                        release_contract.validate_release(work, env)

    def test_lightweight_tag_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(Path(tmp))
            _git(work, "tag", "v1.0.0")
            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v1.0.0",
                "GITHUB_REF": "refs/tags/v1.0.0",
                "GITHUB_SHA": sha,
            }
            with self.assertRaisesRegex(release_contract.ReleaseContractError, "annotated tag"):
                release_contract.validate_release(work, env)

    def test_annotated_tag_pointing_to_different_commit_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, first_sha = _create_repo_fixture(Path(tmp))
            _git(work, "tag", "-a", "v1.0.0", "-m", "Release 1.0.0")
            (work / "extra.txt").write_text("second commit\n", encoding="utf-8")
            _git(work, "add", "extra.txt")
            _git(work, "commit", "-m", "Second commit")
            _git(work, "push", "origin", "main")
            _git(work, "fetch", "--no-tags", "origin", "+refs/heads/main:refs/remotes/origin/main")
            second_sha = _git(work, "rev-parse", "HEAD")
            self.assertNotEqual(first_sha, second_sha)

            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v1.0.0",
                "GITHUB_REF": "refs/tags/v1.0.0",
                "GITHUB_SHA": second_sha,
            }
            with self.assertRaisesRegex(release_contract.ReleaseContractError, "peels to commit"):
                release_contract.validate_release(work, env)

    def test_non_main_commit_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, _ = _create_repo_fixture(Path(tmp), gradle_version="1.0.0")
            _git(work, "checkout", "-b", "feature/unmerged")
            (work / "build.gradle.kts").write_text(
                'group = "me.manga.kira"\nversion = "1.0.1"\n',
                encoding="utf-8",
            )
            (work / "CHANGELOG.md").write_text(
                "# Changelog\n\n## [1.0.1] - 2026-07-20\n\n- Unmerged change.\n",
                encoding="utf-8",
            )
            _git(work, "add", "build.gradle.kts", "CHANGELOG.md")
            _git(work, "commit", "-m", "Unmerged branch commit")
            branch_sha = _git(work, "rev-parse", "HEAD")
            _git(work, "tag", "-a", "v1.0.1", "-m", "Unmerged tag")

            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v1.0.1",
                "GITHUB_REF": "refs/tags/v1.0.1",
                "GITHUB_SHA": branch_sha,
            }
            with self.assertRaisesRegex(
                release_contract.ReleaseContractError, "not an ancestor of refs/remotes/origin/main"
            ):
                release_contract.validate_release(work, env)

    def test_gradle_version_mismatch_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(
                Path(tmp),
                gradle_version="1.0.0",
                changelog="# Changelog\n\n## [2.0.0] - 2026-07-19\n\n- Major release.\n",
            )
            _git(work, "tag", "-a", "v2.0.0", "-m", "Release 2.0.0")
            env = {
                "GITHUB_REF_TYPE": "tag",
                "GITHUB_REF_NAME": "v2.0.0",
                "GITHUB_REF": "refs/tags/v2.0.0",
                "GITHUB_SHA": sha,
            }
            with self.assertRaisesRegex(release_contract.ReleaseContractError, "build.gradle.kts"):
                release_contract.validate_release(work, env)

    def test_missing_or_empty_changelog_heading_rejected(self) -> None:
        cases = [
            ("missing heading", "# Changelog\n\n## [0.9.0] - 2026-07-01\n\n- Older.\n"),
            ("undated heading", "# Changelog\n\n## [1.0.0]\n\n- Missing date.\n"),
            ("invalid calendar date", "# Changelog\n\n## [1.0.0] - 2026-02-30\n\n- Bad date.\n"),
            (
                "empty notes before next heading",
                "# Changelog\n\n## [1.0.0] - 2026-07-19\n\n## [0.9.0] - 2026-07-01\n\n- Older.\n",
            ),
            (
                "subheading and reference link only",
                "# Changelog\n\n## [1.0.0] - 2026-07-19\n\n### Added\n\n"
                "[1.0.0]: https://example.invalid/v1.0.0\n",
            ),
        ]
        for label, changelog_text in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as tmp:
                _, work, sha = _create_repo_fixture(
                    Path(tmp), gradle_version="1.0.0", changelog=changelog_text
                )
                _git(work, "tag", "-a", "v1.0.0", "-m", "Release 1.0.0")
                env = {
                    "GITHUB_REF_TYPE": "tag",
                    "GITHUB_REF_NAME": "v1.0.0",
                    "GITHUB_REF": "refs/tags/v1.0.0",
                    "GITHUB_SHA": sha,
                }
                with self.assertRaisesRegex(release_contract.ReleaseContractError, "CHANGELOG.md"):
                    release_contract.validate_release(work, env)

    def test_cli_returns_nonzero_on_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            _, work, sha = _create_repo_fixture(Path(tmp))
            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = release_contract.main(
                    ["--repo-root", str(work)],
                    env={"GITHUB_REF_TYPE": "branch", "GITHUB_REF_NAME": "main", "GITHUB_SHA": sha},
                )
            self.assertEqual(code, 1)
            self.assertIn("Release contract FAILED:", stderr.getvalue())


class ReleaseWorkflowPolicyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.raw = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        cls.lines = cls.raw.splitlines()
        cls.jobs = _extract_job_blocks(cls.lines)

    def test_top_level_permissions_are_contents_read_only(self) -> None:
        top_permissions = _extract_mapping_under(self.lines, "permissions", indent=0)
        self.assertEqual(top_permissions, {"contents": "read"})

    def test_jobs_split_into_validate_and_publish_only(self) -> None:
        self.assertEqual(list(self.jobs.keys()), ["validate", "publish"])

    def test_validate_job_has_no_write_permissions_and_no_environment(self) -> None:
        validate_lines = self.jobs["validate"]
        validate_text = "\n".join(validate_lines)
        self.assertIn("    runs-on: ubuntu-24.04", validate_lines)
        self.assertEqual(
            _extract_mapping_under(validate_lines, "permissions", indent=4),
            {"contents": "read", "packages": "read"},
        )
        self.assertFalse(
            any(line.startswith("    environment:") for line in validate_lines),
            "validate job must not declare a protected deployment environment",
        )
        self.assertNotIn(": write", validate_text)
        self.assertIn("fetch-depth: 0", validate_text)
        self.assertIn("persist-credentials: false", validate_text)
        self.assertIn("GITHUB_TOKEN: ${{ github.token }}", validate_text)
        self.assertIn('http.https://github.com/.extraheader="$auth_header"', validate_text)
        self.assertIn("unset auth_header", validate_text)
        self.assertIn("refs/remotes/origin/main", validate_text)
        self.assertIn("python3 -B scripts/ci/release_contract.py", validate_text)
        self.assertIn("KIRA_PACKAGES_USER:", validate_text)
        self.assertIn("KIRA_PACKAGES_READ_TOKEN:", validate_text)
        self.assertIn("./gradlew --no-daemon clean check bootJar cyclonedxBom", validate_text)
        self.assertIn("retention-days: 7", validate_text)

    def test_publish_job_requires_validate_and_production_environment(self) -> None:
        publish_lines = self.jobs["publish"]
        publish_text = "\n".join(publish_lines)
        self.assertIn("    needs: validate", publish_lines)
        self.assertIn("    runs-on: ubuntu-24.04", publish_lines)
        self.assertIn("    environment: production", publish_lines)
        self.assertEqual(
            _extract_mapping_under(publish_lines, "permissions", indent=4),
            {
                "contents": "write",
                "packages": "write",
                "id-token": "write",
                "attestations": "write",
            },
        )
        self.assertIn("fetch-depth: 0", publish_text)
        self.assertIn("persist-credentials: false", publish_text)
        self.assertIn("GITHUB_TOKEN: ${{ github.token }}", publish_text)
        self.assertIn('http.https://github.com/.extraheader="$auth_header"', publish_text)
        self.assertIn("unset auth_header", publish_text)
        self.assertIn("refs/remotes/origin/main", publish_text)
        self.assertIn("python3 -B scripts/ci/release_contract.py", publish_text)

    def test_all_workflow_actions_are_pinned_to_full_commit_sha(self) -> None:
        uses_lines = [
            match.group(1)
            for line in self.lines
            if (match := re.match(r"^\s*(?:-\s*)?uses:\s*([^\s#]+)", line))
        ]
        self.assertGreater(len(uses_lines), 0)
        for action_ref in uses_lines:
            with self.subTest(action=action_ref):
                self.assertRegex(
                    action_ref,
                    r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_./-]+@[0-9a-f]{40}$",
                    "every action must be pinned to a 40-hex commit SHA",
                )

    def test_validate_job_enforces_supply_chain_observability_smoke_and_cve_gates(self) -> None:
        validate_text = "\n".join(self.jobs["validate"])
        for required in (
            "osv-scanner@sha256:",
            "gitleaks",
            "promtool",
            "alerts.test.yaml",
            "unittest discover -s scripts/ci",
            "scripts/smoke/container-smoke.sh",
            "scripts/ci/grype.yaml",
            "--fail-on high",
        ):
            self.assertIn(required, validate_text)

    def test_publish_job_attests_container_jar_and_sboms(self) -> None:
        publish_text = "\n".join(self.jobs["publish"])
        self.assertEqual(publish_text.count("actions/attest-build-provenance@"), 2)
        self.assertIn("subject-digest: ${{ steps.image.outputs.digest }}", publish_text)
        self.assertIn("subject-path:", publish_text)
        self.assertIn("build/libs/kira-backend-*.jar", publish_text)
        self.assertIn("build/reports/cyclonedx/bom.json", publish_text)
        self.assertIn("build/reports/cyclonedx/bom.xml", publish_text)

    def test_ci_workflow_enforces_container_cve_scan_with_pinned_grype(self) -> None:
        ci_text = (ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        self.assertIn("scripts/ci/grype.yaml", ci_text)
        self.assertIn("grype_version=0.118.0", ci_text)
        self.assertIn("--fail-on high", ci_text)
        self.assertIn("docker:${BUILDX_IMAGE_ID}", ci_text)
        self.assertIn('env -i PATH="$PATH" HOME="$work/home" DOCKER_HOST="${DOCKER_HOST:-}" GRYPE_DB_CACHE_DIR="$work/db"', ci_text)
        self.assertTrue((ROOT / "scripts" / "ci" / "grype.yaml").is_file())

    def test_release_workflow_eliminates_publish_toctou_and_scrubs_grype_env(self) -> None:
        validate_text = "\n".join(self.jobs["validate"])
        publish_text = "\n".join(self.jobs["publish"])
        scrub_cmd = 'env -i PATH="$PATH" HOME="$work/home" DOCKER_HOST="${DOCKER_HOST:-}" GRYPE_DB_CACHE_DIR="$work/db"'

        # Both validate and publish scrub the environment for Grype and upload failure reports.
        self.assertIn(scrub_cmd, validate_text)
        self.assertIn("path: build/reports/grype.json", validate_text)
        self.assertIn("steps.grype_scan.outcome == 'failure'", validate_text)

        self.assertIn(scrub_cmd, publish_text)
        self.assertIn("path: build/reports/grype.json", publish_text)
        self.assertIn("steps.grype_scan.outcome == 'failure'", publish_text)

        # Publish must never push directly from build-push-action without scanning the exact built image.
        self.assertNotIn("push: true", publish_text)
        self.assertIn("push: false", publish_text)
        self.assertIn("load: true", publish_text)
        smoke_pos = publish_text.index('scripts/smoke/container-smoke.sh "$BUILDX_IMAGE_ID"')
        grype_pos = publish_text.index('"docker:${BUILDX_IMAGE_ID}"')
        login_pos = publish_text.index("docker/login-action@")
        push_pos = publish_text.index('docker push "$tag"')
        self.assertLess(smoke_pos, grype_pos)
        self.assertLess(grype_pos, login_pos)
        self.assertLess(login_pos, push_pos)
        self.assertIn('actual_id="$(docker image inspect --format \'{{.Id}}\' "$tag")"', publish_text)
        self.assertIn('if [[ "$actual_id" != "$BUILDX_IMAGE_ID" ]]; then', publish_text)


if __name__ == "__main__":
    unittest.main()
