---
id: MC-0059
title: "Require JDK 21 and drop the JDK 17 workaround"
status: Done
labels: ["build"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/17
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner states no minimum JDK, and CI runs on whatever JDK the runner image has. The child JVMs of `--jvm-per-target`
set `sun.stdout.encoding` and decode with the default charset only for JDK 17, where the writers of Clojure follow the
default charset and not `stdout.encoding`. The parallel workers of ADR 0011 may use JDK 21 APIs.

### Fix

- The README says that the runner needs JDK 21 or later.
- CI installs Temurin 21, so the lowest JDK that the runner supports is the one that CI tests.
- A child JVM gets `-Dstdout.encoding=UTF-8` and `-Dstderr.encoding=UTF-8`, and the parent reads its output as UTF-8. On
  JDK 18 and later, the writers of Clojure follow `stdout.encoding`. A test gives the child `-Dfile.encoding` and
  `-Dstdout.encoding` and `-Dstderr.encoding` of ISO-8859-1, and prints to the output and the error through Java and
  through Clojure.
- The options set only the streams of the JVM. A process that a child starts, and a message that the JVM writes itself,
  such as `-Xlog` output, must be UTF-8, and the reference says so.

<!-- SECTION:DESCRIPTION:END -->
