# ADR 0015: Write The Reports Of A Run Of Several Targets

## Status

Accepted, 2026-12-07 (proposed 2026-12-07)

## Context

This record replaces one part of [ADR 0010](0010-run-several-targets-in-one-command.md): its rule for the report files
of a run of several targets. ADR 0010 says: "With more than one target, `-r` and `--html` name a folder, and the runner
writes `<target>.edn` and `<target>.html` in it." The other parts of ADR 0010 stay.

With that rule, `-r report.edn` makes a folder with the name `report.edn/`. The option table called the option
`-r FILE`, so a folder with a file name surprised users.

Agents and CI steps that check a run want one result: for each target its exit code, counts, survivors and time, and the
totals and the exit code of the run. On a consumer project with 8 targets (2026-12-04), agents wrote their own JSON
status file for each command, and scripts that merged the EDN reports of the targets.

## Decision

With several targets, an `-r` path that ends in `.edn` gets one EDN file for the whole run. Any other `-r` path and
every `--html` path name a folder with one file for each target, as before.

The parts:

- The one file holds `:targets`, a vector of the target reports in run order, `:totals`, the sum of the counts, `:exit`,
  the exit code of the run, and `:duration-ms`, the time of the run.
- `:targets` is a vector, not a map. The EDN reader gives a hash map for more than eight entries, so a map loses the run
  order. Each report has `:target`, and a target given twice has two reports.
- Each target report is the report of a run of one target. It also has `:exit` and `:duration-ms` for that target. A
  report of one target, and each file in a report folder, gets the same two keys. No other key changes.
- `--jvm-per-target` writes the same one file. The parent builds it from the reports of the child JVMs.
- A run that stops early writes the file. It holds the targets that finished and the target that stopped, with
  `:stopped`.
- When a folder already exists at an `.edn` path, the run stops before it starts and tells the user. An earlier version
  made that folder.
- `--html` keeps one page for each target. A page for each target is easy to read, and one page for all targets is not
  needed yet.

## Options

### One file when the path ends in `.edn`, else a folder (chosen)

- Good, because an agent or a CI step reads one file, and the file name looks like what it is.
- Good, because a path without `.edn` keeps the folder with a file for each target, so a script that reads those files
  can stay.
- Bad, because the ending of a path changes what the runner writes. The reference and the option text must say so.
- Bad, because a user of an earlier version who gave `-r report.edn` with several targets has a folder there. The run
  stops and tells the user to remove it.

### Always a folder, and a new option for one summary file (rejected)

- Good, because no path changes its meaning.
- Bad, because the user learns one more option, and a folder with a file name still surprises.

### Always one file (rejected)

Rejected because it removes the files for each target, which scripts read today, for no gain over the chosen option.

### JSON in place of EDN (deferred)

- Good, because tools in other languages read JSON with no extra library.
- Bad, because the runner writes EDN everywhere else: the report of one target, the cache and the child reports. JSON
  needs a library or a writer of its own.

## Consequences

- A run of several targets with `-r run.edn` gives one file to read. Agents and CI steps need no merge script.
- Every EDN report has `:exit` and `:duration-ms`.
- A run with an old `report.edn/` folder stops with exit code 2 until the user removes the folder.
- The reference describes both cases of `-r` and shows the one file in an example.

## Confirmation

- Several targets with `-r run.edn` give one file with all targets in run order, totals that equal the sum of the
  targets, and `:exit` equal to the exit code of the command.
- A path without `.edn` gives a folder with one file for each target, each with `:exit` and `:duration-ms`.
- One target keeps the keys of its report and adds `:exit` and `:duration-ms`.
- `--jvm-per-target` gives the same one file, also when a child JVM writes no report.
- A folder at the `.edn` path stops the run before its baseline, with exit code 2.

## Implementation

1. MC-0069: the one file, the two new keys, the folder check, the tests and the reference.

## Revisit when

- A user needs the one file and the files for each target from the same run.
- A user or a tool outside Clojure asks for JSON.
- A run of many targets needs one HTML page that leads with the gaps of all targets.

## More Information

- The task:
  [MC-0069](../../backlog/tasks/mc-0069%20-%20Write-one-machine-readable-result-for-a-run-of-several-targets.md).
- The rule this record replaces: "Options for one target only" in
  [ADR 0010](0010-run-several-targets-in-one-command.md).
- The keys of the report: [the reference](../reference.md#reports).
