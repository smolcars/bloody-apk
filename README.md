<img src="assets/icon.svg" width="64" height="64" alt="">

# bloody-apk

**Build Android apps fast, without changing your project.**

> [!WARNING]
> **This is an early experiment.** It makes debug APKs for apps with one module that are written in Kotlin, and has only
> been tried on one app. Keep using Gradle for everything you release.

## What it is

You keep your project as it is, Gradle files included. bloody asks Gradle once how your app is set up, then does the
building itself. It asks again when a build file or a resource changes.

It has one job: getting your code onto your phone as quickly as possible. It doesn't replace everything Gradle can do,
such as custom build steps and the ones plugins add. If your project needs something bloody doesn't support, it stops
and tells you why, so you never get a wrong build.

## Status

| Step | |
|---|---|
| Read the project's setup from Gradle | ✅ Works |
| Generate code with KSP | ✅ Works |
| Compile Kotlin, only what changed | ✅ Works |
| Turn compiled code into an APK, sign and install it | ✅ Works for debug builds |
| Resources and manifest | Gradle still does these |
| Java code | Not started |
| Apps with more than one module | Not started |
| Release builds | Not started |

So far it has been tried on one real app, [noah](https://github.com/smolcars/noah), on a Mac with Gradle 9.6, Android
Gradle Plugin 9.4 and Kotlin 2.4. Older versions of Kotlin don't work yet. Linux is untested, and Windows isn't supported.

## Speed

From an edit to a finished APK of noah (446 Kotlin files) on an M4 Mac, with both tools warmed up:

| | bloody | Gradle |
|---|---|---|
| Nothing changed | 0.01 s | 0.6 s |
| One line changed inside a function | 0.5 s | 2.0 s |

Running KSP and compiling all of the Kotlin takes about as long as with Gradle (17 s and 18 s), because both use the same
compiler. An edit to a resource isn't faster yet either, because Gradle still handles those.

The APK has the same files and the same code as Gradle's. Only the packing differs: bloody spreads the code over the dex
files in another way and doesn't compress it, which makes the APK a bit larger.

## Try it

You need [Blood](https://github.com/anomalyco/blood), Java 17 or later, and an app that already builds with `./gradlew`.

```sh
git clone https://github.com/smolcars/bloody-apk
cd bloody-apk
blood build -o bloody
./bloody run ~/my-app debug
```

That makes the APK, installs it on the connected phone or emulator and opens the app. Use `build` instead of `run` to only
make the APK. `debug` is the build variant.

The first run takes a while, because it asks Gradle for the setup and compiles everything. Run it again after an edit
and it does only what changed.

bloody keeps its files in your project's `.gradle/bloody` folder and in `~/.bloody`. Delete both to remove it.

## How it works

- `sync.blood` asks Gradle for the setup, using `jvm/export.init.gradle`, and remembers everything that setup depends on.
- `kotlin.blood` works out which source files changed.
- `shape.blood` ignores edits inside functions when it decides whether KSP has to run, because KSP can't see those.
- `apk.blood` lets Gradle make an APK without your code whenever a resource or the manifest changes, and adds the code to it.
- `worker.blood` hands the work to `jvm/Worker.java`, which keeps KSP, the Kotlin compiler and Android's own tools loaded
  between builds. It quits after an hour without work.

## License

[MIT](LICENSE). Not affiliated with Google or Gradle, Inc. Android is a trademark of Google LLC, and Gradle is a trademark
of Gradle, Inc.

Created in [T3 Code](https://t3.codes).
