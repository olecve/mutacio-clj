---
id: MC-0033
title: "Stop when -d names a constant"
status: Idea
labels: ["cli", "bug"]
priority: low
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

ADR 0002 says that `-d` naming a constant stops the run. The scope check accepts every known definition name, constants
included, and then selects no mutant.

### Failure scenario

```clojure
(def ^:const width true)
```

With `-d width`, the run gives zero mutants, lists `width` under constants, and exits 0. No baseline runs.

### Evidence

`src/mutacio/forms.clj:405`: the scope check does not reject constants. ADR 0002 says it should.

### Fix

Reject a constant named with `-d` during the scope check, with a message that says why constants get no mutant.

### Notes

Severity: low. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
