<img src="assets/icon.svg" width="64" height="64" alt="">

# bloody-gradle

Created in [T3 Code](https://t3.codes).

A fast way to build Android apps that keeps your Gradle files. Gradle runs only to read the project's setup; everything
after that skips it. Early prototype: so far it compiles the Kotlin of apps that have a single module, and doesn't make
an APK yet. A project it can't build correctly is refused with the reason.

```sh
blood build -o bloody
./bloody sync PROJECT VARIANT     # read the setup from Gradle, such as: ./bloody sync ~/app debug
./bloody kotlin PROJECT VARIANT   # compile what changed; syncs again by itself when a build file changes
```

- `sync.blood` asks Gradle for the setup (`jvm/export.init.gradle`) and tracks every file and variable it read.
- `kotlin.blood` works out which sources changed.
- `worker.blood` talks to `jvm/Worker.java`, a JVM that keeps the Kotlin compiler warm and exits after an idle hour.

State lives in the project's `.gradle/bloody` folder and in `~/.bloody`.
