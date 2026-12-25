# Release process

Kira backend uses semantic versions. The application version in `build.gradle.kts`, the heading in
`CHANGELOG.md`, and the Git tag must agree. Release tags have the form `vMAJOR.MINOR.PATCH`; the first
production release is `v1.0.0`.

## Reproducible release gate

From a clean checkout of the intended release commit:

```bash
./gradlew --no-daemon clean check bootJar cyclonedxBom
docker run --rm -v "$PWD/gradle.lockfile:/src/gradle.lockfile:ro" \
  ghcr.io/google/osv-scanner@sha256:64e86bec6df2466feea5137fc7c78fb3b7c21ec077f014d7130f64810e50676b \
  scan source --lockfile /src/gradle.lockfile
docker buildx build --load \
  --build-arg VERSION=1.0.0 \
  --build-arg VCS_REF="$(git rev-parse HEAD)" \
  --build-arg BUILD_DATE=1970-01-01T00:00:00Z \
  --tag "kira-backend:1.0.0-$(git rev-parse --short=12 HEAD)" .
scripts/smoke/container-smoke.sh "kira-backend:1.0.0-$(git rev-parse --short=12 HEAD)"
```

The Gradle archives disable timestamps and use a stable entry order. The wrapper distribution and
container/scanner bases are SHA-256 pinned. Dependency locks are committed and must be updated
deliberately with `./gradlew dependencies --write-locks` whenever dependencies change. CI also runs
strict Kubeconform validation over the rendered Kubernetes base and a full-history Gitleaks scan.

## Enforced workflow gates

`.github/workflows/release.yml` uses least-privilege top-level permissions (`contents: read`) and
splits release execution into two jobs on `ubuntu-24.04`:

1. **`validate` (read-only, no environment):** checks out the tagged commit with `fetch-depth: 0`
   and `persist-credentials: false`, fetches `origin/main`, runs
   `python3 -B scripts/ci/release_contract.py`, builds and verifies the release via
   `./gradlew --no-daemon clean check bootJar cyclonedxBom` (with `KIRA_PACKAGES_USER` and
   `KIRA_PACKAGES_READ_TOKEN`), and uploads the validated JAR and CycloneDX SBOM artifacts. This
   job has only `contents: read` and `packages: read` permissions and cannot access the `production`
   environment or publish releases/images.
2. **`publish` (`needs: validate`, `environment: production`):** waits for `validate` to succeed
   and for `production` environment approval, re-checks out with `fetch-depth: 0` and
   `persist-credentials: false`, re-fetches `origin/main`, re-runs
   `python3 -B scripts/ci/release_contract.py` after approval, downloads the validated JAR and SBOM
   artifacts, builds and pushes both the semantic-version tag and full Git-SHA tag to
   `ghcr.io/kira-manga/kira-backend`, attaches SLSA build provenance, and creates the GitHub
   release. Write permissions (`contents: write`, `packages: write`, `id-token: write`,
   `attestations: write`) exist only on this approval-gated job.

`scripts/ci/release_contract.py` fails closed unless every invariant holds:

- `GITHUB_REF_TYPE` is `tag` and `GITHUB_REF_NAME` strictly matches
  `^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$` (no prerelease suffixes or leading zeros).
- `refs/tags/<tag>` is an annotated Git tag object (`git cat-file -t == "tag"`), rejecting
  lightweight tags, and its peeled commit (`refs/tags/<tag>^{commit}`) equals `GITHUB_SHA` and
  `HEAD`.
- `GITHUB_SHA` is an ancestor of `refs/remotes/origin/main` (`git merge-base --is-ancestor`).
- `build.gradle.kts` declares a single top-level `version = "X.Y.Z"` equal to the stripped tag
  version.
- `CHANGELOG.md` contains a unique dated heading `## [X.Y.Z] - YYYY-MM-DD` (valid ISO date) with
  non-empty release notes.

All third-party workflow actions are pinned to immutable 40-character commit SHAs. Repository-scoped
`GITHUB_TOKEN` permissions are used for GHCR and GitHub Releases; no registry credential is
committed.

## External GitHub governance prerequisites

Workflow YAML and `scripts/ci/release_contract.py` cannot protect repository settings by
themselves. **EXTERNAL CONFIGURATION REQUIRED** in the `kira-manga/Kira-backend` GitHub repository
settings before treating release or server3 deployment entry points as protected:

1. **Branch protection / ruleset on `main`:** block direct pushes and force-pushes, require pull
   requests with approving review, require CI status checks (`verify`, `supply-chain`,
   `observability-rules`, `container`), and disallow admin bypass for routine changes.
2. **Tag protection / ruleset on `v*.*.*`:** restrict tag creation to authorized release
   maintainers and block deletion or re-pointing of existing release tags.
3. **Protected `production` environment:** configure non-bypassable required reviewers and restrict
   eligible deployment branches/tags to `main` (for `deploy-server3.yml`) and `v*.*.*` release tags
   (for `release.yml`).

## Publishing

Create a release only after `main` is green, `build.gradle.kts` has the target version, and
`CHANGELOG.md` has the matching dated heading and release notes:

```bash
git tag -s v1.0.0 -m "Kira backend 1.0.0"
git push origin main v1.0.0
```

If signed Git tags are unavailable on the release workstation, use an annotated tag (`git tag -a`)
and rely on the GitHub Actions artifact provenance. Lightweight tags are rejected by
`scripts/ci/release_contract.py`. Never move or recreate an existing release tag.
