# AGENTS.md: Vesta for Android

Rules for anyone, human or agent, who changes this repository. `README.md` explains the build, the pinned contract and push.

## Handover

- **Start with [hestia #532](https://github.com/mateusz-klatt/hestia/issues/532).** It lists the unfinished branches of hestia, vesta and vesta-android, the decisions already made and the reviews that are still owed.
- **Keep unfinished work on GitHub.** Push work in progress to its branch, also when it doesn't compile yet, and say so in the commit message. A local branch, a stash or an agent's memory doesn't count.
- **Every unfinished branch needs a PR or an issue** that says what it is for, what is done, what is left and what it depends on. Put decisions and review findings there too.
- **Delete a branch only** when its PR is merged, or when you can name the change that did the same job another way.

## Build and test

- CI runs `./gradlew --no-daemon :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest`.
- Coverage comes from `./gradlew --no-daemon -PsonarCoverage=true :app:createDebugUnitTestCoverageReport`. Aim for at least 90% on new code.
- CI also runs `python3 scripts/check_localizations.py`. A new user-visible string needs a translation in every shipped locale.
- `contracts/hestia-connection.openapi.json` is generated with `scripts/hestia_contract.py`, as `README.md` describes. Don't edit it by hand.

## Changes and reviews

- `master` changes only through a PR: one topic each, squash-merged at the reviewed commit with `gh pr merge <N> --squash --match-head-commit <sha>`.
- Before a merge: green CI, a passing SonarCloud gate with no new issues, and an approval from a reviewer whose model family is not the author's. Any exception in force is in hestia #532.
- Alarm, presence, push, login, pairing and migration code needs two independent approvals.
- A code change after an approval needs another review of that change.
- A regression test must fail without its fix.

## Compatibility

- Deployed servers can be older than the app. Ask for newer behaviour with `X-Hestia-Contract-Version`, and keep working when the server doesn't know it.
- An update must keep the stored login, the pairing and the alarm settings. Test a storage change against files from the previous version, and against a process that stops between two writes.
- A failed or unclear permission check must not turn off alarm notifications or presence reports.

## Privacy

- This repository is public. Use synthetic data only (`*.example.test`, `hestia.example`): no real names, places, amounts, hosts or tokens in code, tests, screenshots, commits or PR text.
- Never commit `app/google-services.json`, keystores or passwords. The owner sets GitHub secrets and environments.
- Publishing to a store is the owner's decision.
- Write code, comments, commits and PR text in English. Only translations are in other languages.
