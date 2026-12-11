---
id: MC-0102
title: "Time each stage of the baseline"
status: Done
labels: ["run", "report"]
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: ["https://github.com/olecve/mutacio-clj/pull/52"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

On cljs-patrol (commit b0075a5, v0.1.7, target `cljs-patrol.groups.reagent` with two definitions), a run after an edit
took 155 s, and its baseline 134 s. The tests in the baseline took 82 s by `:test-namespace-ms`. About 52 s, 40% of the
baseline, goes to something the report does not time. `:baseline-ms` in `shared-baseline` covers the file guard's first
snapshot, the recording run, the git ignore list, the guard's start, and the cache write. The recording run itself
covers wrapping the vars, loading or running fixtures, and the tests. Any of these can hold the 52 s.

### Fix

- Record the time of each stage of the baseline in the EDN report, in whole ms, such as `:baseline-stages` with the
  snapshot before, the recording run, the test time inside it, the git ignore list, the guard start and the cache write.
  Name the keys plainly.
- Add the largest stages to the table "Where the time went" of `.github/scripts/mutation_summary.clj`.
- Measure the cljs-patrol run again and write in this task where the 52 s go, with the next step to cut it.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Added `:baseline-stages` to target EDN reports. Its whole-millisecond values sum to `:baseline-ms`, including
  `:other-ms` for unassigned work and rounding. Reuse reports only the stages it performed.
- Added `:baseline-recording-stages` for wrapping, recorded test times, fixtures and test-run overhead, undoing the
  wrappers, and the rest of recording. These values sum to `:recording-ms`; they are not extra baseline work.
- Retried recordings sum their stages, including the failed attempt. Restoring vars before retrying and the plain
  fallback have their own baseline stages. The final plain run's test times remain in `:test-namespace-ms`.
- Added `:test-load-ms` for loading the test namespaces in `load-namespaces`. This happens before the shared baseline,
  outside both `:load-ms` and `:baseline-ms`.
- Added baseline-stage columns to the CI summary, with empty cells for old reports. The console and cache keep their
  existing timing data; the new timing fields go only in the EDN report.
- Added isolated tests for real and reused baselines, stage totals, cache contents, time attribution, retry and plain
  fallback timing, test namespace loading, and summary columns. The existing summary tests cover old reports.

### Repository example

Ran once on 2026-12-11:

```bash
nice clojure -M:test:mutate mutacio.parser -d sym-name -t mutacio.parser-test -r /tmp/mc-0102-parser-baseline.edn
```

All 5 mutants were killed. Deleted `.mutate-cache/` afterward. The sandbox rejected lowering the process priority, but
`nice` still ran the command. The report recorded:

```clojure
{:baseline-ms 245
 :baseline-stages {:cache-key-ms 75
                   :guard-snapshot-ms 37
                   :record-targets-ms 0
                   :var-snapshot-ms 0
                   :recording-ms 7
                   :git-ignored-ms 84
                   :guard-start-ms 32
                   :cache-write-ms 4
                   :other-ms 6}
 :baseline-recording-stages {:wrap-ms 0
                             :tests-ms 3
                             :fixtures-and-test-overhead-ms 3
                             :unwrap-ms 0
                             :other-ms 1}
 :test-load-ms 11}
```

Here, git's ignore list took 84 ms, cache-key work took 75 ms, and the guard snapshots and startup took 69 ms. The
recording itself took 7 ms. The stage totals match the 245 ms baseline exactly. This small repository run does not
locate cljs-patrol's missing 52 s. The next step is to repeat that run on cljs-patrol, compare these stages, and reduce
the largest one.

## Measured on cljs-patrol

2026-12-11, cljs-patrol b0075a5 in a scratch clone, target `cljs-patrol.groups.reagent` with two definitions, all tests,
after a comment edit, this branch through `:local/root`: wall 130 s, `:baseline-ms` 113747.

| Stage                                  | ms    |
| -------------------------------------- | ----- |
| `:recording-ms` (two recording runs)   | 41051 |
| `:plain-ms` (the plain run after them) | 72430 |
| all other stages together              | 266   |

The gap was not overhead: recording failed twice on `cljs-patrol.integration.analysis-test/full-analysis-test`
(`(= 1 (count (:defattrs-as-data spade-result)))` got 2), so the runner ran a plain baseline and turned off test
selection: every mutant runs all 1794 tests. It fails with the target `groups.reagent` or `groups.spade`, not with
`groups.colors` or `parser`. MC-0103 finds and fixes the cause.
