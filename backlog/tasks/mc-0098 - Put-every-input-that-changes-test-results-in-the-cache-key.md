---
id: MC-0098
title: "Put every input that changes test results in the cache key"
status: Next
labels: ["cache", "bug"]
priority: medium
created_date: "2026-12-10"
updated_date: "2026-12-10"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The cache key (`cache/project-key`) hashes the files under the project's source, test and resource paths, the classpath
as a string, the runner version and the options. Some inputs that change test results are not in it. When one of them
changes, a run reuses old mutant outcomes, and since MC-0074 also the old baseline, so a definition can show as
uncovered or a mutant as killed when a fresh run says otherwise.

Review round 5 of PR 47 found these, with read-only probes:

- **JVM properties, environment variables and the JDK.** Run `-d f` while a property turns off a call to `g`, then turn
  it on and run `-d g`: the reused baseline marks `g` uncovered.
- **Dependencies that change without a path change:** a replaced SNAPSHOT jar, or an edit in a sibling `:local/root`
  folder outside the project. The classpath string stays the same.
- **Project files outside the hashed paths** that tests read, such as a root-level `config.edn`. There is no way to
  declare them as inputs.
- **File permissions:** the key hashes paths and bytes only. Removing the executable bit of a script under `resources/`
  that tests run makes the unmutated suite fail, but a reused baseline skips that check (review round 6 of PR 47).
- **Empty classpath entries:** `str/split` drops a trailing empty entry, which Java reads as the current folder, so `CP`
  and `CP:` give the same key. `absolute-classpath` keeps it, so a parent started with `CP:` cannot reuse its record in
  a child.

These existed for the mutant outcome cache before PR 47. PR 47 adds the baseline to what they affect.

### Fix ideas

- Hash the contents (or size and modification time) of every classpath entry outside the project: jars and folders.
- Add the JDK version to the key. Properties and environment variables are too many to hash: document that a change in
  them needs `--fresh`, or add an option that names the ones to hash.
- An option, or a key in `deps.edn` alias args, that names extra input files or folders to hash.
- Split the classpath the way Java does, keeping empty entries, in both `classpath-roots` and the key.
- The reference lists what the key holds and when to use `--fresh`.

<!-- SECTION:DESCRIPTION:END -->
