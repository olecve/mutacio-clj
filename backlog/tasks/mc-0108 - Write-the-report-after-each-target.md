---
id: MC-0108
title: "Write the report after each target"
status: Done
labels: ["report", "run"]
dependencies: []
created_date: "2026-12-16"
updated_date: "2026-12-17"
references: ["https://github.com/olecve/mutacio-clj/pull/61"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run of several targets writes its combined EDN report only at the end. When CI cancels the run, every result is lost.
On 2026-12-15, the mutation check of PR 58 was cancelled at its 60-minute limit. It had finished all of `mutacio.main`
and 46 mutants of `mutacio.socket-worker`, but it left no report and no artifact. The survivors of `mutacio.main` were
only in the log, and those of `mutacio.socket-worker` were only counts.

### Fix

- Write the EDN report, and the HTML page when asked for, after each target. The last write has the same content as
  today.
- Mark a report that does not cover all targets, so that a reader and the job summary do not take it for a full run.
- Write to a temporary file and move it into place, so a run that ends during a write leaves the previous report.
- The write must not trip the file guard or change a cache key, also when the report is inside the project.
- Decide whether to write after each definition too. One large target can take most of the time.

### Acceptance checks

- [x] A run ended after its first target leaves a readable report with that target, marked as partial.
- [x] A full run's report is the same as today.
- [x] The job summary of a cancelled run shows the finished targets and says that the run is partial.
- [x] A report path inside the project stops no run.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Write at each target boundary in both run modes. Do not write after each definition: a definition does not complete a
  target, and saving on every definition would add repeated report work. A single target keeps one final write.
- Find the sources first, so a mistyped target keeps the earlier report. With one JVM per target, only the child finds
  that, after the removal. Then remove old requested EDN reports, HTML pages and reserved temporary siblings before
  namespace loading and cache key construction. Fail setup if a destination cannot be cleared. Resolve destinations
  before removal to preserve file symlinks.
- Reserve the exact sibling `<report-path>.mutacio.tmp`. Render and write there, then replace atomically. Fall back only
  for `AtomicMoveNotSupportedException`; clean up after a write or move fails.
- Pass exact guard exclusions to children and handoff JVMs. Exclude new parent folder entries without excluding their
  other contents. Add exclusions only to the live guard after saving the baseline, keeping its record and write hashes.
- Defer outputs inside cache source trees and classpath directories until the end, even if git ignores them. This
  conservative choice keeps later JVMs' keys stable. Check both given and resolved paths: a link inside a source tree
  can supply bytes to the key from outside that tree. Paths outside those trees keep finished targets after
  cancellation.
- Record output setup in `:report-prepare-ms` and completed report writes in `:report-write-ms`, in whole milliseconds.
  Rendering and file work count. A report cannot include its own write or later writes. The combined report counts the
  parent's work; private child reports count the child's work.
- Keep the final report's existing meaning for ordinary early stops. Only intermediate combined reports have partial
  markers. Per-target reports and pages cover whole targets.
- Both workflows already use `always()` for job summaries and uploads, including cancellation, so neither needs a
  change. Fast tests check those conditions and the partial summary's wording.
- Add no mutation skip markers or literal skips. Keep the guard namespace's existing skip unchanged: the runner uses it
  to check mutants, so mutating it can break the run. Its own fast tests and hand-planted bugs check the new logic.

## Verification

The full suite passes outside the sandbox, with real sockets and worker JVMs. Formatting, lint and the Markdown check
pass. Codex planted 36 bugs by hand, one at a time, and each failed a named fast test. One test kills a real JVM after
its first target and reads the partial report.
