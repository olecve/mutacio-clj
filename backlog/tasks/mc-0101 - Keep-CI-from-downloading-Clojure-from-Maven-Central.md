---
id: MC-0101
title: "Keep CI from downloading Clojure from Maven Central"
status: Next
labels: ["ci", "bug"]
priority: medium
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: []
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
