---
id: MC-0040
title: "Live terminal view when attached to a terminal"
status: Idea
labels: ["report"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The plain progress lines of MC-0039 work in CI logs and pipes, but in a terminal a long run could show more: a progress
bar, the elapsed time, the definition that runs now, and the survivors as they come.

### Why

A run on a whole namespace can take minutes. A live view shows that it works and how much is left, without scrolling.

### Fix

Only when the run is attached to a terminal (`(System/console)` is not nil), redraw one status area, such as:

```text
[17/29] ████████░░░░░░  1m 12s   usage-errors   2 survived
```

Keep the plain lines of MC-0039 as the default for CI and pipes.

### Notes

Options to study, no choice yet:

- progrock (weavejester): a small Clojure progress bar that redraws one line.
- JLine 3: terminal size, raw mode, colors and status lines. Most Clojure REPL tools use it.
- Lanterna: a full text GUI in Java, with an old, unmaintained Clojure wrapper.
- A Bubble Tea style (charmbracelet, Go): model, update and view as pure functions, with ready components such as a
  progress bar and a spinner. It fits Clojure well; check for a JVM port, or a small loop on top of JLine.

Keep the dependencies small: other projects pull this library in. Needs MC-0039 first.

<!-- SECTION:DESCRIPTION:END -->
