import com.android.apksig.util.RunnablesExecutor;
import com.android.signflinger.SignedApk;
import com.android.signflinger.SignedApkOptions;
import com.android.tools.r8.AssertionsConfiguration;
import com.android.tools.r8.ByteDataView;
import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.DesugarGraphConsumer;
import com.android.tools.r8.DexFilePerClassFileConsumer;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;
import com.android.tools.r8.origin.Origin;
import com.android.tools.r8.origin.PathOrigin;
import com.android.zipflinger.BytesSource;
import com.android.zipflinger.ZipArchive;
import com.android.zipflinger.ZipSource;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.StandardProtocolFamily;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;
import org.jetbrains.kotlin.buildtools.api.BaseIncrementalCompilationConfiguration;
import org.jetbrains.kotlin.buildtools.api.CompilationResult;
import org.jetbrains.kotlin.buildtools.api.KotlinLogger;
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains;
import org.jetbrains.kotlin.buildtools.api.SourcesChanges;
import org.jetbrains.kotlin.buildtools.api.jvm.ClassSnapshotGranularity;
import org.jetbrains.kotlin.buildtools.api.jvm.JvmPlatformToolchain;
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmClasspathSnapshottingOperation;
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmCompilationOperation;

/**
 * Keeps the Kotlin compiler loaded between builds. Args: SOCKET IMPL_CLASSPATH.
 *
 * <p>A request is "key<TAB>value" lines ending with "go". The reply is compiler output, then one line starting with NUL
 * that says "ok" or "fail".
 */
public final class Worker {
    static final long IDLE_MS = 60 * 60 * 1000;

    public static void main(String[] args) throws Exception {
        Path socket = Path.of(args[0]);
        List<Path> impl = new ArrayList<>();
        for (String entry : args[1].split(File.pathSeparator)) impl.add(Path.of(entry));
        KotlinToolchains kotlin = KotlinToolchains.loadImplementation(impl);

        Files.deleteIfExists(socket);
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX); Selector selector = Selector.open()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            server.configureBlocking(false);
            server.register(selector, SelectionKey.OP_ACCEPT);
            while (selector.select(IDLE_MS) > 0) {
                selector.selectedKeys().clear();
                try (SocketChannel client = server.accept()) {
                    if (client != null) serve(kotlin, client);
                } catch (IOException e) {
                    System.err.println("client went away: " + e);
                }
            }
        }
        // The socket stays: a new worker may have replaced it already, and `bloody` cleans up dead ones.
        // KSP leaves threads behind that would keep the process alive.
        System.exit(0);
    }

    static void serve(KotlinToolchains kotlin, SocketChannel client) throws IOException {
        client.configureBlocking(true);
        BufferedReader in = new BufferedReader(Channels.newReader(client, StandardCharsets.UTF_8));
        BufferedWriter out = new BufferedWriter(Channels.newWriter(client, StandardCharsets.UTF_8));
        Request request = Request.read(in);
        if (request == null) return;
        // A build that was killed can leave a worker behind that is still writing. So the next one waits for it here, and what
        // a killed build still had in the queue is dropped.
        try (var file = FileChannel.open(request.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = file.lock()) {
            client.configureBlocking(false);
            if (client.read(ByteBuffer.allocate(1)) < 0) return;
            client.configureBlocking(true);
            answer(kotlin, request, out);
        }
    }

    static void answer(KotlinToolchains kotlin, Request request, BufferedWriter out) throws IOException {
        boolean ok = false;
        try {
            if (request.settings.containsKey("link")) ok = resources(request, out);
            else if (request.settings.containsKey("base")) ok = pack(request, out);
            else ok = request.ksp.isEmpty() ? compile(kotlin, request, out) : generate(request, out);
        } catch (Exception | LinkageError e) {
            e.printStackTrace();
            out.write("e: worker failed: " + (e instanceof InvocationTargetException ? e.getCause() : e) + "\n");
        }
        if (!ok && !request.present()) out.write("e: a source file disappeared in the meantime; run it again\n");
        out.write("\0" + (ok ? "ok" : "fail") + "\n");
        out.flush();
    }

    static final class Request {
        Path dest, work, lock;
        boolean full;
        final List<String> args = new ArrayList<>();
        final List<Path> sources = new ArrayList<>();
        /** The jars with the app's own {@code R}. A change to anything else on the classpath comes with "full". */
        final List<Path> own = new ArrayList<>();
        final List<File> modified = new ArrayList<>(), removed = new ArrayList<>();
        /** KSP's jars. Without any, this is a Kotlin compile. */
        final List<File> ksp = new ArrayList<>();
        final List<File> processors = new ArrayList<>();
        final List<String> excluded = new ArrayList<>();
        /** Values for the setters of KSP's configuration, or for {@link Worker#pack} or {@code Resources}, by name. */
        final Map<String, List<String>> settings = new LinkedHashMap<>();

        String setting(String name) {
            return settings.get(name).get(0);
        }

        boolean present() {
            return sources.stream().allMatch(Files::exists);
        }

        /** Null when the client hung up before "go", so a half-sent request never compiles. */
        static Request read(BufferedReader in) throws IOException {
            Request r = new Request();
            for (String line; (line = in.readLine()) != null; ) {
                if (line.equals("go")) return r;
                int tab = line.indexOf('\t');
                String value = line.substring(tab + 1);
                switch (line.substring(0, Math.max(tab, 0))) {
                    case "dest" -> r.dest = Path.of(value);
                    case "work" -> r.work = Path.of(value);
                    case "lock" -> r.lock = Path.of(value);
                    case "full" -> r.full = true;
                    case "arg" -> r.args.add(value);
                    case "src" -> r.sources.add(Path.of(value));
                    case "own" -> r.own.add(Path.of(value));
                    case "mod" -> r.modified.add(new File(value));
                    case "del" -> r.removed.add(new File(value));
                    case "jar" -> r.ksp.add(new File(value));
                    case "processor" -> r.processors.add(new File(value));
                    case "exclude" -> r.excluded.add(value);
                    case "set" -> {
                        String[] pair = value.split("=", 2);
                        r.settings.computeIfAbsent(pair[0], k -> new ArrayList<>()).add(pair[1]);
                    }
                    default -> throw new IOException("bad request line: " + line);
                }
            }
            return null;
        }
    }

    static boolean compile(KotlinToolchains kotlin, Request r, BufferedWriter out) throws Exception {
        JvmPlatformToolchain jvm = JvmPlatformToolchain.from(kotlin);
        Files.createDirectories(r.dest);
        Files.createDirectories(r.work);
        // Left behind by a compile that was killed partway, or that lost a source file while it ran. Either can leave
        // classes that the compiler has no record of, so only a full compile clears them out.
        Path running = r.work.resolveSibling("running");
        boolean full = r.full || Files.exists(running);
        if (full && !r.full) out.write("the last compile didn't finish cleanly, so everything is recompiled\n");
        // Kotlin finds the code that used a member of R's classes, but not always the code that used a class that is gone.
        List<String> classes = new ArrayList<>();
        for (Path jar : r.own) try (ZipFile zip = new ZipFile(jar.toFile())) { zip.stream().forEach(e -> classes.add(e.getName())); }
        Path last = r.work.resolveSibling("R.txt");
        full |= !Files.exists(last) || !Files.readAllLines(last).equals(classes);
        Files.writeString(running, "");
        try (KotlinToolchains.BuildSession session = kotlin.createBuildSession()) {
            List<Path> snapshots = new ArrayList<>();
            for (Path jar : r.own) {
                var op = jvm.classpathSnapshottingOperationBuilder(jar);
                op.set(JvmClasspathSnapshottingOperation.GRANULARITY, ClassSnapshotGranularity.CLASS_MEMBER_LEVEL);
                Path file = r.work.resolveSibling("R" + snapshots.size() + ".snap");
                session.executeOperation(op.build()).saveSnapshot(file.toFile());
                snapshots.add(file);
            }

            JvmCompilationOperation.Builder op = jvm.jvmCompilationOperationBuilder(r.sources, r.dest);
            op.getCompilerArguments().applyArgumentStrings(r.args);
            SourcesChanges changes = full ? SourcesChanges.Unknown.INSTANCE : new SourcesChanges.Known(r.modified, r.removed);
            var ic = op.snapshotBasedIcConfigurationBuilder(r.work, changes, snapshots);
            ic.set(BaseIncrementalCompilationConfiguration.FORCE_RECOMPILATION, full);
            // A failed compile must roll back both the classes and the compiler's records of them. With only the first,
            // the next compile sees every declaration in the failed file twice.
            ic.set(BaseIncrementalCompilationConfiguration.BACKUP_CLASSES, true);
            ic.set(BaseIncrementalCompilationConfiguration.KEEP_IC_CACHES_IN_MEMORY, true);
            op.set(JvmCompilationOperation.INCREMENTAL_COMPILATION, ic.build());
            var result = session.executeOperation(op.build(), kotlin.createInProcessExecutionPolicy(), new ClientLogger(out));
            boolean ok = result == CompilationResult.COMPILATION_SUCCESS;
            if (!r.present()) return false;
            if (ok) Files.write(last, classes);
            if (ok || result == CompilationResult.COMPILATION_ERROR) Files.delete(running);
            return ok;
        }
    }

    /** The last KSP used, because loading it takes seconds. */
    static List<File> kspJars;
    static ClassLoader kspLoader;

    /** Runs KSP the way its Gradle plugin does. Everything goes through reflection because each project brings its own version. */
    static boolean generate(Request r, BufferedWriter out) throws Exception {
        // KSP's records can't be trusted after a run that failed or was killed, so only a clean one is built upon.
        Path running = r.work.resolveSibling("running");
        boolean full = r.full || Files.exists(running);
        Files.writeString(running, "");
        if (full) delete(r.work);
        // KSP puts back what is still good from its own copies.
        delete(r.dest);

        if (!r.ksp.equals(kspJars)) {
            kspLoader = new URLClassLoader(urls(r.ksp), ClassLoader.getPlatformClassLoader());
            kspJars = r.ksp;
        }
        Class<?> builderType = kspLoader.loadClass("com.google.devtools.ksp.processing.KSPJvmConfig$Builder");
        Object builder = builderType.getConstructor().newInstance();
        r.settings.put("SourceRoots", List.of());
        r.settings.put("CachesDir", List.of(r.work.toString()));
        r.settings.put("OutputBaseDir", List.of(r.dest.toString()));
        for (String kind : List.of("Kotlin", "Java", "Class", "Resource")) {
            String folder = Map.of("Class", "classes", "Resource", "resources").getOrDefault(kind, kind.toLowerCase());
            r.settings.put(kind + "OutputDir", List.of(r.dest.resolve(folder).toString()));
        }
        if (!full) {
            r.settings.put("ModifiedSources", r.modified.stream().map(File::getPath).toList());
            r.settings.put("RemovedSources", r.removed.stream().map(File::getPath).toList());
        }
        for (var setting : r.settings.entrySet()) {
            Method setter = null;
            for (Method m : builderType.getMethods()) if (m.getName().equals("set" + setting.getKey())) setter = m;
            if (setter == null) throw new NoSuchMethodException("this version of KSP has no setting " + setting.getKey());
            setter.invoke(builder, value(setter.getParameterTypes()[0], setting.getValue()));
        }
        ByteArrayOutputStream config = new ByteArrayOutputStream();
        new ObjectOutputStream(config).writeObject(builderType.getMethod("build").invoke(builder));

        PrintStream console = System.out;
        try (URLClassLoader loader = new URLClassLoader(urls(r.processors), kspLoader)) {
            List<Object> providers = new ArrayList<>();
            for (Object p : ServiceLoader.load(loader.loadClass("com.google.devtools.ksp.processing.SymbolProcessorProvider"), loader)) {
                if (!r.excluded.contains(p.getClass().getName())) providers.add(p);
            }
            // KSP itself would go on and generate nothing, but its Gradle plugin refuses this.
            if (providers.isEmpty()) {
                out.write("e: [ksp] No providers found in processor classpath.\n");
                return false;
            }
            // KSP and its processors print their messages.
            ByteArrayOutputStream printed = new ByteArrayOutputStream();
            System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
            boolean ok;
            try {
                Method run = kspLoader.loadClass("com.google.devtools.ksp.impl.KSPLoader").getMethod("loadAndRunKSP", byte[].class, List.class, int.class);
                ok = run.invoke(null, config.toByteArray(), providers, WARNINGS).equals(0);
            } finally {
                out.write(printed.toString(StandardCharsets.UTF_8).replace("\0", ""));
            }
            // KSP makes no folder when it generates nothing, and without one `bloody` would start over.
            Files.createDirectories(r.dest);
            if (ok) Files.delete(running);
            return ok;
        } finally {
            System.setOut(console);
        }
    }

    /** `LogLevel.WARN` in Gradle, whose numbers KSP uses. */
    static final int WARNINGS = 3;

    static Object value(Class<?> type, List<String> values) {
        if (type == List.class) return new ArrayList<>(values.stream().map(File::new).toList());
        if (type == File.class) return new File(values.get(0));
        if (type == boolean.class) return Boolean.valueOf(values.get(0));
        if (type != Map.class) return values.get(0);
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String v : values) pairs.put(v.split("=", 2)[0], v.split("=", 2)[1]);
        return pairs;
    }

    /** The number of dex files the app's own classes are spread over, so that a change only redoes one of them. */
    static final int GROUPS = 16;

    /** The last version of the Android plugin that {@code Resources} was compiled for, and that code. */
    static List<String> tools;
    static Method makeResources;

    static boolean resources(Request r, BufferedWriter out) throws Exception {
        try {
            // A folder of its own, because an `aapt2` whose worker was killed can still be writing to the last one.
            try (var files = Files.list(r.dest)) {
                for (Path old : files.filter(Files::isDirectory).toList()) delete(old);
            }
            Path work = Files.createTempDirectory(r.dest, "new");
            if (!r.settings.get("tool").equals(tools)) {
                // Compiled here, because a version of the plugin that this code doesn't fit must not break anything else.
                Path classes = Files.createDirectories(work.resolve("code"));
                String jars = String.join(File.pathSeparator, r.settings.get("tool"));
                if (ToolProvider.getSystemJavaCompiler().run(null, System.err, System.err, "-nowarn", "-proc:none", "-cp", jars, "-d", classes.toString(), r.setting("code")) != 0) {
                    throw new IOException("bloody doesn't know this version of the Android plugin");
                }
                List<File> all = new ArrayList<>(r.settings.get("tool").stream().map(File::new).toList());
                all.add(classes.toFile());
                ClassLoader loader = new URLClassLoader(urls(all), ClassLoader.getPlatformClassLoader());
                // All of them now, because the next request deletes the files.
                for (String name : files(classes).keySet()) loader.loadClass(name.replace(".class", ""));
                makeResources = loader.loadClass("Resources").getMethod("make", Map.class, Path.class, Path.class);
                tools = r.settings.get("tool");
            }
            makeResources.invoke(null, r.settings, work, r.dest);
            return true;
        } catch (Exception | LinkageError e) {
            e.printStackTrace();
            Throwable cause = e instanceof InvocationTargetException ? e.getCause() : e;
            out.write("resources: " + String.valueOf(cause.getMessage()).lines().findFirst().orElse("") + "\n");
            return false;
        }
    }

    /** Turns the app's classes into dex files, adds those to the APK that Gradle made without them, and signs it. */
    static boolean pack(Request r, BufferedWriter out) throws Exception {
        // Read the way Android's packaging does it: `META-INF/*` means the one at the top.
        List<PathMatcher> excludes = r.settings.getOrDefault("exclude", List.of()).stream()
            .map(e -> FileSystems.getDefault().getPathMatcher("glob:" + (e.startsWith("/") || e.startsWith("*") ? e : "/" + e))).toList();
        Map<String, Callable<byte[]>> classes = new TreeMap<>(), others = new TreeMap<>();
        for (String entry : r.settings.get("classes")) {
            for (var file : files(Path.of(entry)).entrySet()) {
                String name = file.getKey();
                boolean isClass = name.endsWith(".class");
                if (!isClass && excludes.stream().anyMatch(e -> e.matches(Path.of("/" + name)))) continue;
                if ((isClass ? classes : others).put(name, file.getValue()) != null) throw new IOException("the app has two files " + name);
            }
        }

        // Everything in `work` is named after the hash of what it was made from, so nothing there can be out of date.
        Files.createDirectories(r.work);
        byte[] settings = (r.setting("worker") + " " + r.setting("min") + " " + r.setting("modeling")).getBytes(StandardCharsets.UTF_8);
        Map<String, String> hashes = new ConcurrentHashMap<>();
        Map<String, byte[]> fresh = new ConcurrentHashMap<>();
        for (var failed : classes.entrySet().parallelStream().map(c -> {
            try {
                byte[] bytes = c.getValue().call();
                String hash = hash(settings, bytes);
                hashes.put(c.getKey(), hash);
                if (!Files.exists(r.work.resolve(hash))) fresh.put(c.getKey(), bytes);
                return null;
            } catch (Exception e) {
                return e;
            }
        }).filter(Objects::nonNull).toList()) throw failed;
        if (!fresh.isEmpty()) dex(r, fresh, hashes, out);

        List<List<String>> groups = new ArrayList<>();
        for (int i = 0; i < GROUPS; i++) groups.add(new ArrayList<>());
        // An inner class goes with its outer one, because the two are usually compiled together.
        for (String name : classes.keySet()) groups.get(Math.floorMod(name.replaceAll("[$.].*", "").hashCode(), GROUPS)).add(hashes.get(name));
        Set<String> used = new HashSet<>(hashes.values());
        List<Path> dexes = new ArrayList<>();
        for (List<String> group : groups) {
            if (group.isEmpty()) continue;
            Path folder = r.work.resolve("group-" + hash(String.join(" ", group).getBytes(StandardCharsets.UTF_8)));
            used.add(folder.getFileName().toString());
            if (!Files.exists(folder)) merge(r, group, folder, out);
            try (var files = Files.list(folder)) {
                dexes.addAll(files.sorted().toList());
            }
        }

        Path apk = r.dest.resolveSibling(r.dest.getFileName() + ".new");
        Files.copy(Path.of(r.setting("base")), apk, StandardCopyOption.REPLACE_EXISTING);
        KeyStore store = KeyStore.getInstance(new File(r.setting("keystore")), DEBUG_PASSWORD);
        var key = (KeyStore.PrivateKeyEntry) store.getEntry(r.setting("alias"), new KeyStore.PasswordProtection(DEBUG_PASSWORD));
        Set<String> taken = new HashSet<>(ZipArchive.listEntries(apk).keySet());
        try (SignedApk zip = new SignedApk(apk.toFile(), new SignedApkOptions.Builder()
                .setName("CERT").setPrivateKey(key.getPrivateKey()).setCertificates(List.of((X509Certificate) key.getCertificate()))
                .setV1Enabled(false).setV2Enabled(true).setV3Enabled(r.setting("v3").equals("true"))
                .setMinSdkVersion(Integer.parseInt(r.setting("min"))).setExecutor(RunnablesExecutor.MULTI_THREADED).build())) {
            ZipSource resources = new ZipSource(Path.of(r.setting("resources")));
            for (var entry : resources.entries().values()) {
                String name = entry.getName();
                if (!taken.add(name)) throw new IOException("both the app and a library have a file " + name);
                // Android needs uncompressed ones aligned.
                resources.select(name, name, ZipSource.COMPRESSION_NO_CHANGE, entry.isCompressed() ? 0 : 4);
            }
            zip.add(resources);
            int number = 1;
            for (Path dex : dexes) {
                String name;
                do name = "classes" + (number == 1 ? "" : number) + ".dex"; while (number++ > 0 && taken.contains(name));
                // Uncompressed, because that is faster here and on the phone. Android then needs it aligned.
                BytesSource source = new BytesSource(dex, name, Deflater.NO_COMPRESSION);
                source.align(4);
                zip.add(source);
            }
            for (var file : others.entrySet()) {
                if (taken.contains(file.getKey())) throw new IOException("both the app and a library have a file " + file.getKey());
                zip.add(new BytesSource(file.getValue().call(), file.getKey(), Deflater.BEST_SPEED));
            }
        }
        Files.move(apk, r.dest, StandardCopyOption.ATOMIC_MOVE);

        // Renamed first, because a worker killed halfway through would leave a group that looks complete.
        Path old = r.work.resolve("old");
        delete(old);
        try (var all = Files.list(r.work)) {
            for (Path p : all.filter(p -> !used.contains(p.getFileName().toString())).toList()) {
                Files.move(p, old, StandardCopyOption.ATOMIC_MOVE);
                delete(old);
            }
        }
        return true;
    }

    /** What the Android tools use for the key they make on every computer. */
    static final char[] DEBUG_PASSWORD = "android".toCharArray();

    /** Makes one dex file for each class in `fresh`, with the settings of the Android Gradle plugin. */
    static void dex(Request r, Map<String, byte[]> fresh, Map<String, String> hashes, BufferedWriter out) throws Exception {
        Set<String> dependent = ConcurrentHashMap.newKeySet();
        Map<String, byte[]> made = new ConcurrentHashMap<>();
        D8Command.Builder d8 = D8Command.builder(messages(out))
            .setMode(CompilationMode.DEBUG)
            .setMinApiLevel(Integer.parseInt(r.setting("min")))
            .setIntermediate(true)
            .setIncludeClassesChecksum(true)
            .setEnableVerboseSyntheticNames(true)
            .addAssertionsConfiguration(AssertionsConfiguration.Builder::compileTimeEnableAllAssertions)
            // Gradle already put these classes in the APK.
            .setGlobalSyntheticsConsumer((data, type, handler) -> {})
            .setEnableExperimentalMissingLibraryApiModeling(r.setting("modeling").equals("true"))
            .setDesugarGraphConsumer(new DesugarGraphConsumer() {
                @Override public void accept(Origin from, Origin to) { dependent.add(from.toString()); }
                @Override public void finished() {}
            })
            .setProgramConsumer(new DexFilePerClassFileConsumer.ForwardingConsumer(null) {
                @Override public void accept(String type, ByteDataView data, Set<String> types, DiagnosticsHandler handler) {
                    made.put(hashes.get(type.substring(1, type.length() - 1) + ".class"), data.copyByteData());
                }
            });
        for (var c : fresh.entrySet()) d8.addClassProgramData(c.getValue(), new PathOrigin(Path.of(c.getKey())));
        D8.run(d8.build());
        // Such a class would have to be redone when the other one changes. Doesn't happen from Android 7 on.
        if (!dependent.isEmpty()) throw new IOException("the bytecode of these classes depends on other classes, which isn't supported yet: " + dependent);
        // Only now, because the next build takes whatever is here.
        for (var c : made.entrySet()) write(r.work.resolve(c.getKey()), c.getValue());
    }

    /** Puts the dex files of single classes together. */
    static void merge(Request r, List<String> group, Path folder, BufferedWriter out) throws Exception {
        Path made = Files.createDirectories(r.work.resolve("new"));
        delete(made);
        Files.createDirectories(made);
        D8Command.Builder d8 = D8Command.builder(messages(out))
            .setMode(CompilationMode.DEBUG)
            .setMinApiLevel(Integer.parseInt(r.setting("min")))
            .setDisableDesugaring(true)
            .setIncludeClassesChecksum(true)
            .setEnableVerboseSyntheticNames(true)
            .setOutput(made, OutputMode.DexIndexed);
        for (String hash : group) d8.addDexProgramData(Files.readAllBytes(r.work.resolve(hash)), Origin.unknown());
        D8.run(d8.build());
        Files.move(made, folder, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The files in a folder or jar, by relative path. */
    static Map<String, Callable<byte[]>> files(Path entry) throws IOException {
        Map<String, Callable<byte[]>> files = new HashMap<>();
        if (Files.isDirectory(entry)) {
            try (var all = Files.walk(entry)) {
                all.filter(Files::isRegularFile).forEach(p -> files.put(entry.relativize(p).toString(), () -> Files.readAllBytes(p)));
            }
        } else if (Files.exists(entry)) {
            // Closed by the garbage collector.
            ZipFile zip = new ZipFile(entry.toFile());
            zip.stream().filter(e -> !e.isDirectory()).forEach(e -> files.put(e.getName(), () -> zip.getInputStream(e).readAllBytes()));
        }
        return files;
    }

    static String hash(byte[]... parts) throws GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (byte[] part : parts) digest.update(part);
        return HexFormat.of().formatHex(digest.digest(), 0, 16);
    }

    static DiagnosticsHandler messages(BufferedWriter out) {
        return new DiagnosticsHandler() {
            @Override public void error(Diagnostic d) { print("e: ", d); }
            @Override public void warning(Diagnostic d) { print("w: ", d); }
            @Override public void info(Diagnostic d) {}

            void print(String kind, Diagnostic d) {
                try {
                    out.write(kind + d.getOrigin().part() + ": " + d.getDiagnosticMessage() + "\n");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    /** All or nothing, even when the worker is killed halfway. */
    static void write(Path file, byte[] bytes) throws IOException {
        Path part = file.resolveSibling(file.getFileName() + ".part");
        Files.write(part, bytes);
        Files.move(part, file, StandardCopyOption.ATOMIC_MOVE);
    }

    static URL[] urls(List<File> files) throws IOException {
        URL[] urls = new URL[files.size()];
        for (int i = 0; i < urls.length; i++) urls[i] = files.get(i).toURI().toURL();
        return urls;
    }

    static void delete(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (var files = Files.walk(folder)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    record ClientLogger(BufferedWriter out) implements KotlinLogger {
        private void line(String prefix, String message) {
            try {
                out.write((message.startsWith(prefix) ? message : prefix + message).replace("\0", "") + "\n");
            } catch (IOException e) {
                System.err.println("lost output: " + message);
            }
        }

        @Override public boolean isDebugEnabled() { return DEBUG; }
        @Override public void error(String message, Throwable t) { line("e: ", message); if (t != null) t.printStackTrace(); }
        @Override public void warn(String message, Throwable t) { line("w: ", message); }
        @Override public void info(String message) { if (DEBUG) System.err.println(message); }
        @Override public void debug(String message) { if (DEBUG) System.err.println(message); }
        @Override public void lifecycle(String message) { if (DEBUG) System.err.println(message); }
    }

    static final boolean DEBUG = System.getenv("BLOODY_DEBUG") != null;
}
