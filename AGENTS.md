# Working on bloody-apk

bloody-apk builds Android apps much faster than Gradle while people keep their Gradle files. Gradle runs only to read a project's setup, to make release APKs and, for now, to handle the manifest and the resources of projects that `jvm/Resources.java` can't build yet. Read [the README](README.md) and the comments at the top of the files you touch before changing behavior.

## Before coding

- State your assumptions. If a request can mean several things and the choice affects the result, explain the options and ask.
- Say so when there is a simpler way, and push back on complexity that no real project needs yet.
- Decide how you will know it works before you start. For work in several steps, pair each step with its check.

## Keep changes small

- Build only what was asked. No speculative options, single-use abstractions or handling of states that can't happen.
- Follow the conventions around you. Leave unrelated code alone and mention its problems separately.
- Remove what your change makes unused, then read the diff again and cut every line that doesn't serve the request.
- Mark a deliberate limit with `shortcut: <the limit>, <when to upgrade>`.

## Correct first, then fast

- The output must be what Gradle would have made, byte for byte where Gradle's own output is stable. Calling a stale or mixed result "ok" or "up to date" is the worst bug this tool can have.
- When it is unclear whether something changed, do the work again. Assume that files change while a build runs, that a build can be killed at any point and that two can run at once.
- Refuse a project that can't be built correctly, and say why. Never skip or guess silently. Gradle plugins are not supported in general, only the few whose work `jvm/export.init.gradle` recognizes, such as Hilt.
- Anything Gradle reads to decide the setup has to be tracked, so that a change to it triggers a new sync.

## Stack and dependencies

- Write the tool in [Blood](https://github.com/anomalyco/blood). It is young and changes often, so read its skill in `~/.blood/default/share/skill` and check signatures with `blood show --docs` instead of guessing.
- Use Java only in `jvm/`, because the Kotlin compiler, KSP and Android's own tools need a JVM. All but `Worker.java` is separate because the worker compiles it against the project's own Android Gradle Plugin and Hilt. Use Groovy only in `jvm/export.init.gradle`, because only Gradle can read its own files.
- Those tools and their versions come from the project being built. Don't bundle or pin them.
- Prefer the standard library. Add a dependency only for a concrete need that it can't meet.

## Safety and privacy

- Write only to the project's `.gradle/bloody` folder and to `~/.bloody`. Never change a project's own files.
- Build scripts read secrets from the environment and from local files. Store hashes of those values, and never print them. The one exception is what the build scripts give a compiler or the JVM of the unit tests as an argument: those need it as it is, so it is kept in the project's `.gradle/bloody`.
- This repo is public. Keep secrets, personal paths and code from private apps out of commits, tests and issues.

## Verification

- Run `blood check`, `blood test`, `blood lint` and `blood build -o bloody`. Lint has one known warning, about an empty `catch` in `worker.blood`.
- For a bug, reproduce it first, then show that the same steps pass. New logic leaves one small test in `bloody_tests.blood`.
- For anything that affects what is built, compare the output with Gradle's on a copy of a real app, after a full build and after a series of edits that includes broken code, deleted files and shared declarations. Compare full builds with full builds, because the Kotlin compiler itself writes slightly different flags when it compiles incrementally.
- Measure before you claim a speedup. Compare warm with warm and give the median of several runs.
- Report what passed and what you didn't check.

## Publishing

Commit to `main` and push. This repo doesn't use pull requests.
