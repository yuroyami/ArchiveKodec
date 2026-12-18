# Mutation testing

PIT changes one operation at a time in a module's compiled classes (a `<` into `<=`, a
removed call, a return value) and runs the tests that reach it. A mutant the tests catch is
killed; one they miss survived. The score is the share killed; test strength leaves out
mutants no test reaches. `scripts/mutation.py` runs it on the JVM, weekly in CI
(`.github/workflows/mutation.yml`); see design/stage-8-hardening.md, D4.

Recorded at commit `65816bb` with PIT 1.30.2.

| Target | Mutants | Killed | Score | Test strength | Gate |
|---|---:|---:|---:|---:|---:|
| bzip2 | 1112 | 671 | 60.3% | 84.8% | — |
| limits | 166 | 124 | 74.7% | 85.5% | — |
| lzfse | 1143 | 943 | 82.5% | 86.6% | — |

A target gets a gate once its score has held for four weekly runs: that score minus two
points, in `scripts/mutation-gates.json`. Kotlin's generated code (data class methods,
default-argument bridges) adds mutants no test can sensibly kill, so scores stay well under
100%.

## Surviving mutants in limit checks

Methods whose names say they check a limit, a path or a budget. Each survivor is a missing
test, to be written, or a mutant shown equivalent here.

None.
