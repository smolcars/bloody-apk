<img src="assets/icon.svg" width="64" height="64" alt="">

# bloody-apk

**Build Android apps fast, without changing your project.**

> [!WARNING]
> **This is an early experiment.** It is made for debug APKs, and has only been tried on nine apps. Keep using Gradle for
> everything you publish.

## What it is

You keep your project as it is, Gradle files included. bloody asks Gradle once how your app is set up, then does the
building itself. It asks again when a build file or the manifest changes.

It has one job: getting your code onto your phone as quickly as possible. It doesn't replace everything Gradle can do,
such as custom build steps and most of those that plugins add. If your project needs something bloody doesn't support, it
stops and tells you why, so you never get a wrong build.

## Status

| Step | |
|---|---|
| Read the project's setup from Gradle | ✅ Works |
| Generate code with KSP | ✅ Works |
| Compile Kotlin, only what changed | ✅ Works |
| Compile Java | ✅ Works, all of the app's Java at once |
| Hilt, and other plugins that change compiled classes | ✅ Works for Hilt, Firebase Performance and test coverage |
| Turn compiled code into an APK, sign and install it | ✅ Works for debug builds |
| Build the resources: texts, layouts, images | ✅ Works, but Gradle still does it for some apps, such as those with data binding, after an edit to a navigation graph, and in apps with view binding after an edit to the views in a layout or their IDs |
| Run unit tests | ✅ Works with JUnit 4 and Robolectric, but not yet in apps with Hilt or other plugins that change compiled classes |
| Manifest | Gradle still does this |
| Apps with more than one module | ✅ Works, but Gradle still compiles the modules that have no Kotlin or do something unusual, with everything that those use, and it still builds the resources of all |
| Code that the project's own Gradle tasks generate | ✅ Works, Gradle still runs those tasks |
| Java annotation processors with kapt | Not started |
| C and C++ code | ✅ Works with CMake, which Gradle still runs after an edit to that code |
| Apps without Kotlin, and APKs that are only for one type of processor | Not started |
| Release builds, and debug builds with R8 | Gradle still makes and signs these, so they also work for apps that bloody can't build itself. bloody never sees your keys, and leaves out lint's check for releases |

These apps give the same APK as with Gradle, after a full build and after a series of edits:
[noah](https://github.com/smolcars/noah), [Wikipedia](https://github.com/wikimedia/apps-android-wikipedia),
[Fossify Gallery](https://github.com/FossifyOrg/Gallery), [Droid-ify](https://github.com/Droid-ify/client),
[Now in Android](https://github.com/android/nowinandroid), [Tasks](https://github.com/tasks/tasks),
[LibreTube](https://github.com/libre-tube/LibreTube), [Mihon](https://github.com/mihonapp/mihon) and
[Element X](https://github.com/element-hq/element-x-android). That was on a Mac, with Gradle 9.4 to 9.9, Android Gradle Plugin
9.2 to 9.5 and Kotlin 2.2 to 2.5. On Linux only Droid-ify was compared, and Windows isn't supported.

## Speed

From an edit to a finished APK of noah (446 Kotlin files) on an M4 Mac, with both tools warmed up:

| | bloody | Gradle |
|---|---|---|
| Nothing changed | 0.01 s | 0.6 s |
| One line changed inside a function | 0.5 s | 2.0 s |
| One text changed in a resource file | 0.8 s | 1.2 s |

A release takes as long as with Gradle, because Gradle makes it. Nearly all of that is R8, which shrinks the code. With
`-XX:+UseParallelGC` added to `org.gradle.jvmargs` in your `gradle.properties`, noah's went from 37 s to 24 s after a one-line
edit.

Running KSP and compiling all of the Kotlin takes about as long as with Gradle (17 s and 18 s), because both use the same
compiler.

The APK has the same files and the same code as Gradle's. Only the packing differs: bloody spreads the code over the dex
files in another way and doesn't compress it, which makes the APK a bit larger. If your version name or
something else in the app contains the time of the build, it is the time at which Gradle was last asked.

## Try it

You need [Blood](https://github.com/anomalyco/blood), Java 17 or later, and an app that already builds with
`./gradlew` and has version 9.2 or newer of the Android Gradle Plugin.

```sh
git clone https://github.com/smolcars/bloody-apk
cd bloody-apk
blood build -o bloody
./bloody run ~/my-app debug
```

That makes the APK, installs it on the connected phone or emulator and opens the app. Use `build` instead of `run` to only
make the APK. `debug` is the build variant. In a project with more than one app, name the app too: `:wear:debug`.

`./bloody test ~/my-app debug` runs the app's unit tests. Add the names of classes to only run those.

The first run takes a while, because it asks Gradle for the setup and compiles everything. Run it again after an edit
and it does only what changed.

bloody keeps its files in your project's `.gradle/bloody` folder and in `~/.bloody`. Delete both to remove it.

## How it works

- `sync.blood` asks Gradle for the setup, using `jvm/export.init.gradle`, and remembers everything that setup depends on.
- `kotlin.blood` works out which source files changed.
- `shape.blood` ignores edits inside functions when it decides whether KSP has to run, because KSP can't see those.
- `module.blood` does all of that for the app's other modules first. An edit inside a function there doesn't recompile anything
  that uses the module.
- `java.blood` compiles the Java, and `hilt.blood` does the work of Hilt's Gradle plugin with that plugin's own code.
- `apk.blood` lets Gradle make an APK without your code and resources whenever something else in it changes, such as the
  manifest, and adds the code and resources to it.
- `unit.blood` compiles the unit tests, again only what changed, and runs them with `jvm/Tests.java` in as many processes as
  Gradle would.
- `worker.blood` hands the work to `jvm/Worker.java`, which keeps KSP, the Kotlin compiler and Android's own tools loaded
  between builds. It quits after an hour without work.
- `jvm/Transform.java` lets plugins such as Hilt's change compiled classes, and `jvm/Hilt.java` generates what connects them.
- `jvm/Resources.java` builds the resources with the Android Gradle Plugin's own code. Each time Gradle makes the APK above,
  it makes them too, and bloody only uses its own if both are the same.

## License

[MIT](LICENSE). Not affiliated with Google or Gradle, Inc. Android is a trademark of Google LLC, and Gradle is a trademark
of Gradle, Inc.

Created in [T3 Code](https://t3.codes).
