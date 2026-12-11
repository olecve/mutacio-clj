---
id: MC-0101
title: "Keep CI from downloading Clojure from Maven Central"
status: Done
labels: ["ci", "bug"]
priority: medium
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: ["https://github.com/olecve/mutacio-clj/pull/51"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The `test` job failed three times in two days (PRs 47, 49 and 50) in its first `clojure` step, because Maven Central
answered `429 Too Many Requests` for `org.clojure:clojure:pom:1.12.8`. A rerun passed each time. Each failure costs a
rerun and delays a merge.

### Likely cause

`.github/workflows/test.yml` caches `~/.m2/repository` and `~/.gitlibs` under the key `deps-<hash of deps.edn>`. The key
does not change when the Clojure CLI changes, such as the update of `setup-clojure` to 13.7.0 (PR 40), which may ask for
Clojure 1.12.8. With an exact key hit, `actions/cache` does not save the cache again, so the new artifacts are never
stored and each run downloads them. Check this in a run's log: the cache step says whether the key hit, and the first
`clojure` step lists what it downloads.

### Fix ideas

- Add the workflow file and the CLI version to the key, such as
  `deps-${{ hashFiles('deps.edn', '.github/workflows/*.yml') }}`.
- Resolve the deps of every alias once in a step before the checks (`clojure -P -M:test:cljfmt:clj-kondo:mutate`), so a
  cache miss downloads everything once and the cache holds it.
- The same for `pr-mutation.yml` and `nightly.yml`.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

2026-12-11:

- **Cause confirmed** in the log of a passing `test` run on PR 50: `Cache hit for: deps-0db60a…`, then
  `Downloading: org/clojure/clojure/1.12.8/clojure-1.12.8.pom from central` and `.jar`, and at the end
  `Cache hit occurred on the primary key …, not saving cache.` `cli: latest` had moved to Clojure CLI 1.12.8.1686, which
  asks for Clojure 1.12.8; the cache, keyed on `deps.edn` alone, never saved it.
- **Fix**, in `test.yml`, `pr-mutation.yml` and `nightly.yml`:
  - `cli: 1.12.8.1686` instead of `latest`, so the Clojure the CLI asks for changes only with an edit here.
  - The cache key hashes `deps.edn` and `.github/workflows/*.yml`, so a new pin or a changed workflow saves a new cache.
  - `clojure -P -M:test:mutate:cljfmt:clj-kondo` after the cache step fetches every alias once, so a cache miss saves
    all of them.
- **Verify** after the merge: the first run on `main` misses the cache and saves it. A later run says `Cache hit` and
  has no `Downloading:` line.
- Checked locally: the `-P` command runs, and the three workflow files parse as YAML.
- **Docs:** the guide gets the section "Run it each night", with a GitHub Actions workflow for a project that uses the
  runner, built the same way (pinned CLI, the cache key above, `clojure -P`). The README points to it. The example
  parses as YAML.
