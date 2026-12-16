---
id: MC-0107
title: "Set the baseline limit apart from the mutant limits"
status: Done
labels: ["run", "cli"]
created_date: "2026-12-15"
updated_date: "2026-12-15"
references: ["https://github.com/olecve/mutacio-clj/pull/59"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The baseline may take up to 10 minutes. `--timeout MS` is the only way to raise that, and it also replaces every
mutant's own limit (1.5 times its tests' baseline time plus 2 s) with exactly MS, and turns off the second run of a
timed-out mutant. On 2026-12-14, the per-PR mutation check of PR 58 stopped before any mutant: the baseline of this
repository's 820 tests ran past 600000 ms in CI. It took 462 s there before that PR, which added 19 tests that start a
JVM. With `--timeout 1200000`, a mutant that loops would block CI for 20 minutes instead of seconds.

### Fix

- A new option `--baseline-timeout MS` sets only the baseline's limit: the recording runs, the retry and the plain run.
  The default stays 10 minutes. Mutant limits, their second run and `--timeout` keep their meaning. With both options,
  `--timeout` keeps its meaning for mutants and `--baseline-timeout` sets the baseline.
- It changes no outcome, so it stays out of the cache keys. Child JVMs and new JVMs after a stuck mutant get it.
- The per-PR and nightly workflows pass `--baseline-timeout 1200000`.
- The message "The tests ran past N ms before any mutation" names the option to raise.
- The reference and the guide say what it does.

<!-- SECTION:DESCRIPTION:END -->

## Implementation Notes

- Added `--baseline-timeout MS`, validated like `--timeout`. It sets the limit of recording attempts and the plain
  fallback, with priority over `--timeout` for the baseline only. The default stays 600000 ms.
- Mutant and plan limits still use `--timeout` or the accepted baseline time. The new option keeps the default second
  mutant run and stays out of outcome and baseline cache keys.
- Forwarded the limit to child JVMs and baseline workers, including the merged baseline sum check and worker wait.
- Both mutation workflows pass `--baseline-timeout 1200000`. The reference and guide describe the option.
- Added isolated tests with short limits for parsing, baseline attempts, messages, mutant limits and retries, child and
  worker forwarding, merged work limits and unchanged cache keys.
- No local mutation check, commit, push or branch change. CI checks the new branches.

## Verification

- The exact Clojure check commands could not resolve the uncached Clojure 1.12.8 dependency because Maven DNS failed.
  The elevated download request returned `approval request failed`. Project dependencies were left unchanged.
- With a temporary `-Sdeps` override to cached Clojure 1.12.7, `clojure -M:test` passed: 806 tests, 3240 assertions,
  zero failures and errors. This includes 16 new isolated tests.
- `clojure -M:cljfmt check src test test-projects` passed with the same Clojure override and the configured cljfmt
  0.16.4. All Clojure formatting was done by cljfmt.
- `clojure -M:clj-kondo --cache false --lint src test test-projects` passed with temporary overrides to cached Clojure
  1.12.7 and clj-kondo 2026.10.26: zero errors and warnings. The configured clj-kondo 2026.08.04 was not cached.
- With Node v24.22.3 on `PATH`, `npm exec --yes prettier@3.9.9 -- --check "**/*.md"` passed.
- Rerun the exact Clojure commands with the configured versions when dependency downloads are available. CI runs the
  mutation check.
