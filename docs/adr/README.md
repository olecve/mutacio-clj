# Architecture Decision Records

Each record states one decision, the options that were considered, and the condition to revisit it.

ADRs 0001 to 0008 were written in [cljs-patrol](https://github.com/olecve/cljs-patrol), where the runner started, as its
ADRs 0005 to 0012. They are copied here unchanged, but for their numbers and links, so that this repository is
self-contained. Their links to code point to cljs-patrol, mostly at the last commit before the move. cljs-patrol ADR
0016 records the move. New records start at ADR 0009.

| ADR                                                           | Title                                                                   | Status                                                 | Date       | From cljs-patrol |
| ------------------------------------------------------------- | ----------------------------------------------------------------------- | ------------------------------------------------------ | ---------- | ---------------- |
| [0001](0001-mutation-testing-in-one-jvm.md)                   | Test The Tests By Mutation In One JVM                                   | Accepted, partially superseded by cljs-patrol ADR 0016 | 2026-11-21 | ADR 0005         |
| [0002](0002-mutation-test-which-code-the-runner-changes.md)   | Choose Which Code The Mutation Runner Changes                           | Accepted                                               | 2026-11-21 | ADR 0006         |
| [0003](0003-mutation-test-undo-apply-with-a-kept-copy.md)     | Undo An Applied Mutant With A Kept Copy, Not Git                        | Accepted                                               | 2026-11-21 | ADR 0007         |
| [0004](0004-mutation-test-report-in-plain-words.md)           | Show The Mutation Report In Plain Words On A Page Of Its Own            | Accepted                                               | 2026-11-21 | ADR 0008         |
| [0005](0005-mutation-test-replace-a-body-with-nil.md)         | Replace A Function Body With Nil As A Mutant                            | Accepted                                               | 2026-11-21 | ADR 0009         |
| [0006](0006-mutation-test-cache-and-resume.md)                | Keep The Results Of A Mutation Run To Resume And Iterate                | Accepted                                               | 2026-11-21 | ADR 0010         |
| [0007](0007-mutation-test-stop-when-a-test-changes-a-file.md) | Stop A Mutation Run When A Test Changes A File                          | Accepted, partially superseded by 0008                 | 2026-11-23 | ADR 0011         |
| [0008](0008-mutation-test-guard-skips-what-git-ignores.md)    | Skip What Git Ignores In The Mutation Test File Guard                   | Accepted                                               | 2026-11-23 | ADR 0012         |
| [0009](0009-keep-test-fixtures-in-small-test-projects.md)     | Keep Test Fixtures In Small Test Projects                               | Accepted                                               | 2026-11-28 |                  |
| [0010](0010-run-several-targets-in-one-command.md)            | Run Several Target Namespaces In One Command                            | Accepted, partially superseded by 0015 and 0016        | 2026-12-02 |                  |
| [0011](0011-run-mutants-in-parallel-worker-jvms.md)           | Run Mutants In Parallel In Worker JVMs That The Main JVM Feeds          | Proposed                                               | 2026-12-03 |                  |
| [0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) | Talk Between The Main JVM And Its Workers In EDN Over A Loopback Socket | Proposed                                               | 2026-12-04 |                  |
| [0013](0013-supervise-the-worker-jvms.md)                     | Supervise The Worker JVMs                                               | Proposed                                               | 2026-12-04 |                  |
| [0014](0014-keep-mutation-runs-apart.md)                      | Keep Mutation Runs Apart                                                | Proposed                                               | 2026-12-04 |                  |
| [0015](0015-write-the-reports-of-a-run-of-several-targets.md) | Write The Reports Of A Run Of Several Targets                           | Accepted                                               | 2026-12-07 |                  |
| [0016](0016-keep-a-run-going-after-a-stuck-mutant.md)         | Keep A Run Going After A Stuck Mutant                                   | Accepted                                               | 2026-12-07 |                  |
| [0017](0017-check-a-definitions-tests-in-stages.md)           | Check A Definition's Tests In Stages                                    | Accepted, partially superseded by 0020                 | 2026-12-08 |                  |
| [0018](0018-reuse-the-baseline-when-no-file-changed.md)       | Reuse The Baseline When No File Changed                                 | Accepted                                               | 2026-12-08 |                  |
| [0019](0019-record-the-baseline-in-parallel-worker-jvms.md)   | Record The Baseline In Parallel Worker JVMs                             | Proposed                                               | 2026-12-11 |                  |
| [0020](0020-check-a-definitions-tests-in-more-stages.md)      | Check A Definition's Tests In More Stages                               | Proposed                                               | 2026-12-22 |                  |

## Format

Each record has these sections, in this order. The sections in parentheses are optional.

1. **Status.** One line: the status and its date, such as `Proposed, 2026-11-13`. A later status keeps the first date in
   parentheses, such as `Rejected, 2026-11-12 (proposed 2026-11-12)`.
2. **(Outcome).** A dated addendum after a measurement or a change of status. The sections after it keep the proposal as
   it was. At acceptance, they can be aligned with the code, and the Outcome says so.
3. **Context.** The problem, and the facts that a reader can check.
4. **Decision.** One or two sentences that state the decision first. Then the parts of the decision.
5. **Options.** One `###` heading for each option, with its label in parentheses: chosen, rejected or deferred. An
   option with a real trade-off gets one flat list in the MADR style, with items such as `Good, because …` and
   `Bad, because …`. An option that is not possible, or that loses for one clear reason, gets one line: "Rejected
   because …".
6. **Consequences.** What changes, good and bad.
7. **Confirmation.** What must be true before the status changes to `Accepted`.
8. **(Implementation).** The steps, one pull request each.
9. **Revisit when.** The conditions that make the decision worth a new look. Each one is a fact that a reader can check.
10. **More Information.** Links to pull requests, commits, code and sources. A link to a page outside the repository is
    pinned to a tag or a commit. A link to a file in the repository is a relative link.

A record names no author. It is written in Simplified Technical English. A new record that replaces an old one says so
in its Context, and the old record gets the status `Superseded by ADR NNNN`. When it replaces only a part, the old
record keeps its status and adds `; partially superseded by ADR NNNN`.
