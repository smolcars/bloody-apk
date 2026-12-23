import com.android.apksig.util.RunnablesExecutor;
import com.android.signflinger.SignedApk;
import com.android.signflinger.SignedApkOptions;
import com.android.tools.r8.AssertionsConfiguration;
import com.android.tools.r8.ByteDataView;
import com.android.tools.r8.ClassFileResourceProvider;
import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.DesugarGraphConsumer;
import com.android.tools.r8.DexFilePerClassFileConsumer;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;
import com.android.tools.r8.ProgramResource;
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
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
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
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipFile;
import javax.tools.JavaCompiler;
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
            else if (request.settings.containsKey("java")) ok = (!request.settings.containsKey("aggregated") || aggregate(request, out)) && java(request, out);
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
                // The default, but Kotlin before 2.3.20 needs to be told.
                op.set(JvmClasspathSnapshottingOperation.PARSE_INLINED_LOCAL_CLASSES, true);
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

    /** Adds what the Hilt plugin generates to the Java files to compile. */
    static boolean aggregate(Request r, BufferedWriter out) throws Exception {
        Path trees = r.work.resolveSibling("trees"), code = r.work.resolveSibling("code");
        for (Path folder : List.of(trees, code)) {
            delete(folder);
            Files.createDirectories(folder);
        }
        List<File> found = new ArrayList<>(), all = new ArrayList<>();
        for (String entry : r.settings.get("classes")) {
            all.add(new File(entry));
            for (String name : files(Path.of(entry)).keySet()) {
                // The names of the packages in which Hilt notes what it found.
                if (name.matches("(.*/)?(codegen|hilt_aggregated_deps)/[^/]*\\.class")) found.add(new File(entry, name));
            }
        }
        own(r, code).getMethod("aggregate", Map.class, List.class, Path.class).invoke(null, r.settings, found, trees);
        r.sources.addAll(files(trees).keySet().stream().map(trees::resolve).toList());
        Stream<String> classpath = Stream.concat(r.settings.get("library").stream(), all.stream().map(File::getPath));
        r.args.addAll(List.of("-classpath", classpath.collect(Collectors.joining(File.pathSeparator))));
        return true;
    }

    /** Compiles all Java files from scratch, with the arguments that Gradle would use. {@code work} is for the code of annotation processors. */
    static boolean java(Request r, BufferedWriter out) throws Exception {
        for (Path folder : List.of(r.dest, r.work)) {
            delete(folder);
            Files.createDirectories(folder);
        }
        if (r.sources.isEmpty()) return true;
        List<String> args = new ArrayList<>(r.args);
        args.addAll(List.of("-d", r.dest.toString(), "-s", r.work.toString()));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        try (var files = javac.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            return javac.getTask(out, files, null, args, null, files.getJavaFileObjectsFromPaths(r.sources)).call();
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
        // The classes with the names of the app's resources, which can come and go.
        Set<String> names = files(r.own.get(0)).keySet(), classes = new TreeSet<>(names);
        Path last = r.work.resolveSibling("R.txt");
        if (Files.exists(last)) classes.addAll(Files.readAllLines(last));
        if (!full) {
            r.settings.put("ModifiedSources", r.modified.stream().map(File::getPath).toList());
            r.settings.put("RemovedSources", r.removed.stream().map(File::getPath).toList());
            // All of them, because this doesn't know which ones did. Few processors look at them.
            r.settings.put("ChangedClasses", classes.stream().map(name -> name.replace(".class", "").replaceAll("[/$]", ".")).toList());
        }
        for (var setting : r.settings.entrySet()) {
            Method setter = null;
            for (Method m : builderType.getMethods()) if (m.getName().equals("set" + setting.getKey())) setter = m;
            if (setter == null) throw new NoSuchMethodException("this version of KSP has no setting " + setting.getKey());
            setter.invoke(builder, value(setter.getGenericParameterTypes()[0], setting.getValue()));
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
            if (ok) {
                Files.write(last, names);
                Files.delete(running);
            }
            return ok;
        } finally {
            System.setOut(console);
        }
    }

    /** `LogLevel.WARN` in Gradle, whose numbers KSP uses. */
    static final int WARNINGS = 3;

    static Object value(Type type, List<String> values) {
        if (type instanceof ParameterizedType list && list.getRawType() == List.class) {
            return new ArrayList<>(type.getTypeName().contains("java.io.File") ? values.stream().map(File::new).toList() : values);
        }
        if (type == File.class) return new File(values.get(0));
        if (type == boolean.class) return Boolean.valueOf(values.get(0));
        if (!type.getTypeName().startsWith("java.util.Map")) return values.get(0);
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String v : values) pairs.put(v.split("=", 2)[0], v.split("=", 2)[1]);
        return pairs;
    }

    /** The number of dex files the app's own classes are spread over, so that a change only redoes one of them. */
    static final int GROUPS = 16;

    /** The code next to this file that is compiled against a project's own plugins, by the jars of those. */
    static final Map<List<String>, Class<?>> own = new HashMap<>();

    /** Compiled here, because a version of a plugin that this code doesn't fit must not break anything else. */
    static Class<?> own(Request r, Path work) throws Exception {
        List<String> code = r.settings.get("code"), visitors = r.settings.getOrDefault("visitor", List.of());
        List<String> key = Stream.of(r.settings.get("tool"), code, visitors).flatMap(List::stream).collect(Collectors.toList());
        // A plugin from the project itself gets a new jar at the same place.
        for (String jar : r.settings.get("tool")) key.add(Files.getAttribute(Path.of(jar), "unix:ctime").toString());
        if (own.containsKey(key)) return own.get(key);
        Path classes = Files.createDirectories(work.resolve("code"));
        String jars = String.join(File.pathSeparator, r.settings.get("tool"));
        List<String> args = new ArrayList<>(List.of("-nowarn", "-proc:none", "-cp", jars, "-d", classes.toString()));
        args.addAll(code);
        if (!visitors.isEmpty()) args.add(Files.writeString(work.resolve("Visitors.java"), visitors(visitors)).toString());
        if (ToolProvider.getSystemJavaCompiler().run(null, System.err, System.err, args.toArray(String[]::new)) != 0) {
            throw new IOException("bloody doesn't know this version of the plugin");
        }
        List<File> all = new ArrayList<>(r.settings.get("tool").stream().map(File::new).toList());
        all.add(classes.toFile());
        ClassLoader loader = new URLClassLoader(urls(all), ClassLoader.getPlatformClassLoader());
        // All of them now, because the next request deletes the files.
        for (String name : files(classes).keySet()) loader.loadClass(name.replace(".class", ""));
        own.put(key, loader.loadClass(Path.of(r.setting("code")).getFileName().toString().replace(".java", "")));
        return own.get(key);
    }

    /** The code of a class with one object of each of these. They are abstract, because Gradle adds what this adds here. */
    static String visitors(List<String> names) {
        String one = "new %s() { public org.gradle.api.provider.Property<InstrumentationParameters.None> getParameters() { return null; } public InstrumentationContext getInstrumentationContext() { return c; } }";
        return "import com.android.build.api.instrumentation.*;\nfinal class Visitors { static java.util.List<AsmClassVisitorFactory<?>> all(InstrumentationContext c) { return java.util.List.of("
            + names.stream().map(n -> one.formatted(n.replace('$', '.'))).collect(Collectors.joining(", ")) + "); } }\n";
    }

    static boolean resources(Request r, BufferedWriter out) throws Exception {
        try {
            // A folder of its own, because an `aapt2` whose worker was killed can still be writing to the last one.
            try (var files = Files.list(r.dest)) {
                for (Path old : files.filter(Files::isDirectory).toList()) delete(old);
            }
            Path work = Files.createTempDirectory(r.dest, "new");
            own(r, work).getMethod("make", Map.class, Path.class, Path.class).invoke(null, r.settings, work, r.dest);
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
        if (r.settings.containsKey("changes")) {
            Request plugins = Request.read(new BufferedReader(new StringReader(Files.readString(Path.of(r.setting("changes"))) + "go\n")));
            plugins.settings.put("code", r.settings.get("code"));
            Path temporary = Files.createTempDirectory(r.work, "changes");
            @SuppressWarnings("unchecked")
            var changed = (Map<String, byte[]>) own(plugins, temporary).getMethod("change", Map.class, Map.class, List.class, Path.class)
                .invoke(null, plugins.settings, classes, r.settings.get("classes").stream().map(File::new).toList(), temporary);
            delete(temporary);
            changed.forEach((name, bytes) -> classes.put(name, () -> bytes));
        }
        List<String> coverage = r.settings.getOrDefault("coverage", List.of());
        byte[] settings = (r.setting("worker") + " " + r.setting("min") + " " + r.setting("modeling") + " " + r.setting("libraries") + coverage).getBytes(StandardCharsets.UTF_8);
        Map<String, String> hashes = new ConcurrentHashMap<>();
        for (var failed : classes.entrySet().parallelStream().map(c -> {
            try {
                hashes.put(c.getKey(), hash(settings, c.getValue().call()));
                return null;
            } catch (Exception e) {
                return e;
            }
        }).filter(Objects::nonNull).toList()) throw failed;
        // The other classes that the bytecode of a class was made from, by its hash. Few have any, and none do from Android 7 on.
        Map<String, List<String>> needs = new HashMap<>();
        Path needed = r.work.resolve("needs");
        if (Files.exists(needed)) for (String l : Files.readAllLines(needed)) needs.put(l.split(" ")[0], List.of(l.split(" ")).subList(1, l.split(" ").length));
        Map<String, Callable<byte[]>> fresh = new HashMap<>();
        for (var c : classes.entrySet()) if (!Files.exists(r.work.resolve(key(c.getKey(), hashes, needs)))) fresh.put(c.getKey(), c.getValue());
        if (!fresh.isEmpty()) try (URLClassLoader jacoco = new URLClassLoader(urls(coverage.stream().map(File::new).toList()), ClassLoader.getPlatformClassLoader())) {
            if (!coverage.isEmpty()) for (var some : List.of(fresh, classes)) count(r, jacoco, some);
            dex(r, fresh, classes, hashes, needs, out);
        }

        List<List<String>> groups = new ArrayList<>();
        for (int i = 0; i < GROUPS; i++) groups.add(new ArrayList<>());
        // An inner class goes with its outer one, because the two are usually compiled together.
        for (String name : classes.keySet()) groups.get(Math.floorMod(name.replaceAll("[$.].*", "").hashCode(), GROUPS)).add(key(name, hashes, needs));
        Set<String> used = new HashSet<>(Set.of("needs"));
        groups.forEach(used::addAll);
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
        boolean v1 = r.setting("v1").equals("true");
        String maker = "";
        if (v1) try (ZipFile base = new ZipFile(apk.toFile())) {
            maker = new Manifest(base.getInputStream(base.getEntry("META-INF/MANIFEST.MF"))).getMainAttributes().getValue("Created-By");
        }
        try (SignedApk zip = new SignedApk(apk.toFile(), new SignedApkOptions.Builder()
                .setName("CERT").setPrivateKey(key.getPrivateKey()).setCertificates(List.of((X509Certificate) key.getCertificate()))
                .setV1Enabled(v1).setV1CreatedBy(maker).setV2Enabled(true).setV3Enabled(r.setting("v3").equals("true"))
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

    /** The classes of the libraries that D8 looked at last, and the hash that stands for them, because listing them takes a while. */
    static String libraries;
    static Map<String, Callable<byte[]>> libraryClasses;

    /** The name of a class's dex file: a hash of all that it was made from. */
    static String key(String name, Map<String, String> hashes, Map<String, List<String>> needs) throws GeneralSecurityException {
        Set<String> all = new TreeSet<>();
        Deque<String> todo = new ArrayDeque<>(List.of(name));
        while (!todo.isEmpty()) {
            String each = todo.pop();
            if (all.add(each)) todo.addAll(needs.getOrDefault(hashes.getOrDefault(each, ""), List.of()));
        }
        if (all.size() == 1) return hashes.get(name);
        String parts = name + all.stream().map(n -> "\n" + n + " " + hashes.get(n)).collect(Collectors.joining());
        return hash(parts.getBytes(StandardCharsets.UTF_8));
    }

    /** Makes the classes note which of their code ran, for projects that measure the coverage of tests. */
    static void count(Request r, ClassLoader jacoco, Map<String, Callable<byte[]>> classes) throws Exception {
        Object how = jacoco.loadClass("org.jacoco.core.runtime.OfflineInstrumentationAccessGenerator").getConstructor().newInstance();
        Object instrumenter = jacoco.loadClass("org.jacoco.core.instr.Instrumenter").getConstructor(jacoco.loadClass("org.jacoco.core.runtime.IExecutionDataAccessorGenerator")).newInstance(how);
        Method instrument = instrumenter.getClass().getMethod("instrument", byte[].class, String.class);
        List<Pattern> not = r.settings.get("uncovered").stream().map(Pattern::compile).toList();
        classes.replaceAll((name, bytes) -> not.stream().anyMatch(p -> p.matcher(name).matches()) ? bytes : () -> (byte[]) instrument.invoke(instrumenter, bytes.call(), name));
    }

    /** Makes one dex file for each class in `fresh`, with the settings of the Android Gradle plugin. Updates `needs`. */
    static void dex(Request r, Map<String, Callable<byte[]>> fresh, Map<String, Callable<byte[]>> classes, Map<String, String> hashes,
                    Map<String, List<String>> needs, BufferedWriter out) throws Exception {
        // The first of two classes with the same name wins, like when the app runs.
        Map<String, Callable<byte[]>> known = new HashMap<>(classes);
        if (!r.setting("libraries").equals(libraries)) {
            Map<String, Callable<byte[]>> all = new HashMap<>();
            for (String entry : r.settings.getOrDefault("library", List.of())) files(Path.of(entry)).forEach(all::putIfAbsent);
            all.keySet().removeIf(name -> !name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class"));
            libraryClasses = all;
            libraries = r.setting("libraries");
        }
        libraryClasses.forEach(known::putIfAbsent);
        Map<String, Set<String>> found = new ConcurrentHashMap<>();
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
                @Override public void accept(Origin from, Origin to) {
                    // `libraries` stands for the classes that aren't the app's.
                    if (hashes.containsKey(to.toString())) found.computeIfAbsent(from.toString(), k -> ConcurrentHashMap.newKeySet()).add(to.toString());
                }
                @Override public void finished() {}
            })
            .setProgramConsumer(new DexFilePerClassFileConsumer.ForwardingConsumer(null) {
                @Override public void accept(String type, ByteDataView data, Set<String> types, DiagnosticsHandler handler) {
                    made.put(type.substring(1, type.length() - 1) + ".class", data.copyByteData());
                }
            })
            .addClasspathResourceProvider(new ClassFileResourceProvider() {
                @Override public Set<String> getClassDescriptors() { return known.keySet().stream().map(n -> "L" + n.replace(".class", ";")).collect(Collectors.toSet()); }
                @Override public ProgramResource getProgramResource(String type) {
                    String name = type.substring(1, type.length() - 1) + ".class";
                    try {
                        return known.containsKey(name) ? ProgramResource.fromBytes(new PathOrigin(Path.of(name)), ProgramResource.Kind.CF, known.get(name).call(), Set.of(type)) : null;
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            })
            .addLibraryFiles(r.settings.getOrDefault("boot", List.of()).stream().map(Path::of).toList());
        List<String> desugar = new ArrayList<>();
        for (String config : r.settings.getOrDefault("desugar", List.of())) desugar.add(Files.readString(Path.of(config)));
        if (!desugar.isEmpty()) d8.addSpecialLibraryConfiguration(String.join("\n", desugar));
        for (var c : fresh.entrySet()) d8.addClassProgramData(c.getValue().call(), new PathOrigin(Path.of(c.getKey())));
        D8.run(d8.build());

        for (String name : fresh.keySet()) needs.remove(hashes.get(name));
        needs.keySet().retainAll(hashes.values());
        found.forEach((name, others) -> needs.put(hashes.get(name), List.copyOf(others)));
        // First, because without it a dex file is only made again.
        write(r.work.resolve("needs"), needs.entrySet().stream().map(n -> n.getKey() + " " + String.join(" ", n.getValue()) + "\n").collect(Collectors.joining()).getBytes(StandardCharsets.UTF_8));
        // Only now, because the next build takes whatever is here.
        for (var c : made.entrySet()) write(r.work.resolve(key(c.getKey(), hashes, needs)), c.getValue());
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
