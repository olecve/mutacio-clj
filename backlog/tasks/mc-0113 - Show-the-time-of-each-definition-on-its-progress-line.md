---
id: MC-0113
title: "Show the time of each definition on its progress line"
status: Idea
labels: ["progress", "ci"]
dependencies: []
created_date: "2026-12-18"
updated_date: "2026-12-18"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The trace of the EDN report shows where a run spends its time. When GitHub kills a run at its time limit, the report of
the target in progress is never written. Then only the console log is left, and its lines have no time. In the nightly
run of 2026-12-17, the slowest definitions came from the time stamps of the CI log, read by hand.

### Fix

End each progress line with the time of that definition, plan checks and mutants together, such as:

```text
regex?  ...  3/3 killed  [12/58]  11.1 min
```

- Use seconds below one minute and minutes above, with one decimal.
- A definition that comes back on a later line, such as for a stuck mutant, shows the time of that line only.
- The EDN report stays as it is.

Build it only if a nightly run shows that the trace leaves the time of a killed run unexplained.

### Acceptance checks

- [ ] Each progress line ends with the time of its definition.
- [ ] A test with a fake clock checks seconds, minutes and the boundary between them.
- [ ] The guide shows the new line.

### Origin

Oleg asked what else the nightly run should log before the next release, 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
