---
id: MC-0062
title: "Run one worker JVM over a socket"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0061"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The worker loop of MC-0061 runs in one JVM. It must run in a child JVM, with a protocol that the output of tests cannot
break ([ADR 0012](../../docs/adr/0012-talk-to-workers-in-edn-over-a-loopback-socket.md), "The protocol between the
JVMs").

### Fix

- The main JVM opens a `ServerSocket` on `127.0.0.1`, port 0, and starts one worker with `--worker`. It writes the port
  and a random token to the standard input of the worker, and sends `:init` with the targets, the tests and the options
  after the worker connects. The worker gets `-Dmutacio.worker=N` and `MUTACIO_WORKER=N`.
- One EDN map on each line, in UTF-8, with only plain data. One reader thread puts the messages on the inbox.
- The standard output and error of the worker go to `.mutate-cache/workers/N.log`. The main JVM keeps their last lines.
- A worker that loses its connection halts. The main JVM ends the worker from a shutdown hook.
- Behind a hidden option. One worker gives the same outcomes as the run in one JVM.

<!-- SECTION:DESCRIPTION:END -->
