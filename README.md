<img src="assets/icon.svg" width="64" height="64" alt="">

# bloody-gradle

**Build Android apps fast, without changing your project.**

> [!WARNING]
> **This is an early experiment, and it can't make an APK yet.** Today it only compiles an app's Kotlin. Keep building
> your app with Gradle.

## What it is

You keep your project as it is, Gradle files included. bloody asks Gradle once how your app is set up, then does the
building itself. It asks again only when a build file changes.

It has one job: getting your code onto your phone as quickly as possible. It doesn't replace everything Gradle can do,
such as custom build steps and the ones plugins add. If your project needs something bloody doesn't support, it stops
and tells you why, so you never get a wrong build.

## Status

| Step | |
|---|---|
| Read the project's setup from Gradle | ✅ Works |
| Compile Kotlin, only what changed | ✅ Works |
| Generate code with KSP | 🚧 In review |
| Resources, manifest and Java | Not started |
| Make, sign and install the APK | Not started |
| Apps with more than one module | Not started |
| Release builds | Not started |

So far it has been tried on one real app, [noah](https://github.com/smolcars/noah), on a Mac with Gradle 9.6, Android
Gradle Plugin 9.4 and Kotlin 2.4. Linux is untested, and Windows isn't supported.

## Speed

The Kotlin step of noah (446 files) on an M4 Mac, with both tools warmed up:

| | bloody | Gradle |
|---|---|---|
| Nothing changed | 7 ms | 450 ms |
| One line changed | 0.3 s | 0.76 s |
| Everything | 16 s | 17 s |

Both run the same Kotlin compiler, so the more there is to compile, the smaller the difference. The compiled classes are
the same, byte for byte.

## Try it

You need [Blood](https://github.com/anomalyco/blood), Java 17 or later, and an app that already builds with `./gradlew`.

```sh
git clone https://github.com/smolcars/bloody-gradle
cd bloody-gradle
blood build -o bloody
./bloody kotlin ~/my-app debug
```

The first run takes a while, because it asks Gradle for the setup and compiles everything. Run it again after an edit
and it compiles only what changed. `debug` is the build variant.

bloody keeps its files in your project's `.gradle/bloody` folder and in `~/.bloody`. Delete both to remove every trace.

## How it works

- `sync.blood` asks Gradle for the setup, using `jvm/export.init.gradle`, and remembers everything that setup depends on.
- `kotlin.blood` works out which source files changed.
- `worker.blood` hands them to `jvm/Worker.java`, which keeps the Kotlin compiler loaded between builds. It quits after an
  hour without work.

## License

[MIT](LICENSE). Not affiliated with Google or Gradle, Inc. Android is a trademark of Google LLC, and Gradle is a trademark
of Gradle, Inc.

Created in [T3 Code](https://t3.codes).
