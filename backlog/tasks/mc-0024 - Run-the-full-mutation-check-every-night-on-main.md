---
id: MC-0024
title: "Run the full mutation check every night on main"
status: Done
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/37
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The full run of the runner on its own code happens only when someone starts it by hand. It takes about 31 min on a
laptop (1859 s, 2026-12-03), so it does not run on each pull request. A survivor, a timeout or a slower run that a
change brings shows only at the next full run by hand.

The runner already checks its own code: `clojure -M:test:mutate --fresh` runs every namespace under `src/`, and `run`,
`cache`, `guard` and `git` stay out with `:mutate/skip`.

### Fix

- A GitHub Actions workflow with a schedule, at an odd minute such as 03:17 UTC, and a manual start. It runs only on
  `main`.
- Skip the run when `main` has not changed since the last successful nightly run.
- Run `clojure -M:test:mutate --fresh` with `-r` and `--html` into a folder.
- Write the job summary: for each target, the mutants, killed, survived, timed out, the score and the run time, and the
  survivors with their place.
- Keep the EDN and HTML reports as artifacts for 30 days.
- Fail the job on a survivor or a run that stops early, so GitHub sends a mail.
- The README or `CLAUDE.md` says where to find the nightly results.

### Notes

- GitHub-hosted runners are free for public repositories, and a job may run up to 6 hours. Check the current limits in
  GitHub's docs when this is done.
- GitHub turns off a scheduled workflow after 60 days with no activity in the repository; it can be turned on again by
  hand.
- Runner speed varies, so the run time shows a trend over several nights, not a single comparison.
- A mutant in `run`, `cache`, `guard` or `git` can break the runner that tests it. They stay out until worker JVMs
  (milestone m-0) run the copy under test apart from the runner.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `.github/workflows/nightly.yml`: a schedule at 03:17 UTC and a manual start, on `main` only. A night is skipped when
  the last successful nightly run had the same commit. The run is
  `clojure -M:test:mutate --fresh -r nightly/run.edn --html nightly/pages`, with one EDN file for all targets (MC-0069)
  and a page for each target.
- `.github/scripts/nightly_summary.clj` writes the job summary from the EDN file: the totals, a table of targets with
  counts, score, time and stop reason, the survivors with their ids, and the 10 slowest definitions by the times of
  MC-0082.
- The artifact `nightly-reports` keeps `nightly/` for 30 days. The last step fails the job when the run exits with 1 or
  2, so GitHub sends a mail. The job has a limit of 240 minutes.
- `CLAUDE.md` says where the results are and how to turn the schedule on again.

## Verification

- GitHub's docs (2026-12-07): standard runners are free and unlimited on public repositories, a job may run 6 hours, and
  a schedule turns off after 60 days with no activity in a public repository.
- The summary script ran on a sample combined report and on a report of one target. cljfmt passes on it.
- The workflow itself runs only on GitHub: start it by hand once after the merge, and check the summary and the
  artifact.
