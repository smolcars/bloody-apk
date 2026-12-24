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
import com.android.tools.r8.errors.InterfaceDesugarMissingTypeDiagnostic;
import com.android.tools.r8.origin.Origin;
import com.android.tools.r8.origin.PathOrigin;
import com.android.zipflinger.BytesSource;
import com.android.zipflinger.ZipArchive;
import com.android.zipflinger.ZipSource;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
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
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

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
            else if (request.settings.containsKey("assets")) ok = join(request);
            else if (request.settings.containsKey("tests")) ok = find(request);
            else if (request.settings.containsKey("seen")) ok = finish(kotlin, request);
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
        /** The jar with the app's own {@code R}, and for its tests its classes too. A change to anything else on the classpath comes with "full". */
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
        // Gradle doesn't run it for Java alone either.
        if (r.sources.stream().noneMatch(s -> s.toString().matches(".*\\.kts?"))) {
            Files.deleteIfExists(r.work.resolveSibling("own.txt"));
            delete(r.dest);
            delete(r.work);
            Files.createDirectories(r.dest);
            return true;
        }
        // Left behind by a compile that was killed partway, or that lost a source file while it ran. Either can leave
        // classes that the compiler has no record of, so only a full compile clears them out.
        Path running = r.work.resolveSibling("running");
        boolean full = r.full || Files.exists(running);
        if (full && !r.full) out.write("the last compile didn't finish cleanly, so everything is recompiled\n");
        TreeMap<String, String> classes = new TreeMap<>();
        for (Path entry : r.own) for (var file : files(entry).entrySet()) {
            // No other code can use the ones without a name.
            if (file.getKey().endsWith(".class") && !file.getKey().matches(".*\\$\\d+\\.class")) classes.put(file.getKey(), hash(file.getValue().call()));
        }
        Path last = r.work.resolveSibling("own.txt");
        Map<String, String> old = new TreeMap<>();
        if (!full && Files.exists(last)) for (String line : Files.readAllLines(last)) old.put(line.split("\t")[0], line.split("\t", 2)[1]);
        full |= !Files.exists(last);
        if (!full) {
            // Kotlin doesn't notice code that only gives the full name of something. So every file with the name of a changed class in it
            // counts as changed, or that of its package when the class only stands for what is outside of classes in Kotlin. Imports don't
            // count, except for one of a whole package, which is an error once nothing is left in there.
            Set<String> names = new TreeSet<>();
            // Of a class that is gone, nothing tells anymore which of the two it was.
            for (String name : old.keySet()) if (!classes.containsKey(name)) {
                String folder = name.replaceAll("[^/]*$", ""), next;
                // With the packages around it that are gone too.
                do {
                    names.add(folder.replace('/', '.'));
                    folder = folder.replaceAll("[^/]*/$", "");
                    next = classes.ceilingKey(folder);
                } while (!folder.isEmpty() && (next == null || !next.startsWith(folder)));
            }
            for (Path entry : r.own) for (var file : files(entry).entrySet()) {
                String name = file.getKey();
                if (!classes.containsKey(name) || classes.get(name).equals(old.get(name))) continue;
                names.add(name.replaceAll(isLoose(file.getValue().call()) ? "[^/]*$" : "(\\$.*)?\\.class$", "").replace('/', '.'));
            }
            Predicate<String> changed = hasAny(names);
            for (Path source : names.isEmpty() ? List.<Path>of() : r.sources) {
                if (r.modified.contains(source.toFile())) continue;
                String code = Files.readString(source).replaceAll("(?m)^\\s*(package|import)\\b[^;*\n]*(;|$)", "").replace("`", " ");
                if (changed.test(code)) r.modified.add(source.toFile());
            }
        }
        Files.writeString(running, "");
        try (KotlinToolchains.BuildSession session = kotlin.createBuildSession()) {
            List<Path> snapshots = new ArrayList<>();
            Path folder = Files.createDirectories(r.work.resolveSibling("snapshots"));
            for (Path entry : r.own) {
                if (!Files.exists(entry)) continue;
                // Other modules bring theirs along.
                Path file = Path.of(entry + ".snap");
                if (!Files.exists(file)) snapshot(jvm, session, entry, file = folder.resolve("new"));
                // Kotlin before 2.4 remembers what was in a file with this name, and doesn't look again. So new contents need a new name.
                Path named = folder.resolve(hash(Files.readAllBytes(file)));
                Files.copy(file, named, StandardCopyOption.REPLACE_EXISTING);
                snapshots.add(named);
            }
            for (String name : files(folder).keySet()) if (!snapshots.contains(folder.resolve(name))) Files.delete(folder.resolve(name));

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
            if (ok) write(last, classes.entrySet().stream().map(e -> e.getKey() + "\t" + e.getValue() + "\n").collect(Collectors.joining()).getBytes(StandardCharsets.UTF_8));
            if (ok || result == CompilationResult.COMPILATION_ERROR) Files.delete(running);
            return ok;
        }
    }

    /** Whether Kotlin code could have one of these full names in it. One can go on in the next line, or after a comment, which counts as one. */
    static Predicate<String> hasAny(Set<String> names) {
        Map<List<String>, Pattern> found = new HashMap<>();
        for (String name : names) {
            List<String> parts = List.of(name.split("\\."));
            String full = Pattern.quote(parts.get(parts.size() - 1)) + "(?!\\w)";
            for (int i = parts.size() - 2; i >= 0; i--) full = Pattern.quote(parts.get(i)) + "\\s*+(/[/*]|\\.\\s*+(/[/*]|" + full + "))";
            // Everything can use what isn't in a package.
            found.put(parts, Pattern.compile(name.isEmpty() ? "" : "(?<!\\w)" + full));
        }
        // Looking for the parts first is much faster.
        return code -> found.entrySet().stream().anyMatch(e -> e.getKey().stream().allMatch(code::contains) && e.getValue().matcher(code).find());
    }

    /** Notes what other Kotlin code can see of the classes in a folder or jar. */
    static void snapshot(JvmPlatformToolchain jvm, KotlinToolchains.BuildSession session, Path entry, Path file) throws Exception {
        var op = jvm.classpathSnapshottingOperationBuilder(entry);
        op.set(JvmClasspathSnapshottingOperation.GRANULARITY, ClassSnapshotGranularity.CLASS_MEMBER_LEVEL);
        // The default, but Kotlin before 2.3.20 needs to be told.
        op.set(JvmClasspathSnapshottingOperation.PARSE_INLINED_LOCAL_CLASSES, true);
        session.executeOperation(op.build()).saveSnapshot(file.toFile());
    }

    /** Whether Kotlin made this class for functions, properties and other names that a file has outside of its classes. */
    static boolean isLoose(byte[] type) {
        int[] kind = {1};
        new ClassReader(type).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public AnnotationVisitor visitAnnotation(String name, boolean visible) {
                return !name.equals("Lkotlin/Metadata;") ? null : new AnnotationVisitor(Opcodes.ASM9) {
                    @Override public void visit(String key, Object value) { if (key.equals("k")) kind[0] = (Integer) value; }
                };
            }
        }, ClassReader.SKIP_CODE);
        // 1 is a normal class and 3 a helper that no code can name.
        return kind[0] != 1 && kind[0] != 3;
    }

    /**
     * Puts the classes and files of a module together in {@code dest}, changed by the module's plugins, and a hash of what other code
     * can see of them in the file {@code seen}. That is what Kotlin's own incremental compiler goes by, which knows about functions that
     * are copied to where they are used, and everything in the class files that isn't inside of a method. The file {@code types} has the
     * latter for each class on its own.
     */
    static boolean finish(KotlinToolchains kotlin, Request r) throws Exception {
        Map<String, Callable<byte[]>> files = new TreeMap<>();
        for (String entry : r.settings.get("classes")) {
            for (var file : files(Path.of(entry)).entrySet()) {
                if (files.put(file.getKey(), file.getValue()) != null) throw new IOException("the module has two files " + file.getKey());
            }
        }
        // Nothing is compiled with the classes that a module has in the APK.
        Path seen = r.setting("seen").isEmpty() ? null : Path.of(r.setting("seen")), snap = Path.of(r.dest + ".snap");
        if (seen != null) Files.deleteIfExists(seen);
        if (r.settings.containsKey("visitor")) {
            Map<String, Callable<byte[]>> classes = new TreeMap<>(files);
            classes.keySet().removeIf(name -> !name.endsWith(".class"));
            files.putAll(change(r, classes, r.settings.get("classes"), Files.createDirectories(r.work)));
        }
        for (String old : files(r.dest).keySet()) if (!files.containsKey(old)) Files.delete(r.dest.resolve(old));
        Files.createDirectories(r.dest);
        // Compilers take an empty folder for a package.
        try (var all = Files.walk(r.dest)) {
            for (Path folder : all.filter(f -> Files.isDirectory(f) && !f.equals(r.dest)).sorted(Comparator.reverseOrder()).toList()) {
                if (folder.toFile().list().length == 0) Files.delete(folder);
            }
        }
        List<byte[]> all = new ArrayList<>(), getters = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (var file : files.entrySet()) {
            byte[] bytes = file.getValue().call();
            Path to = r.dest.resolve(file.getKey());
            Files.createDirectories(to.getParent());
            Files.write(to, bytes);
            boolean isClass = file.getKey().endsWith(".class");
            byte[] visible = isClass ? outline(bytes, "") : (file.getKey() + hash(bytes)).getBytes(StandardCharsets.UTF_8);
            all.add(visible);
            // No code can name `package-info`, but its annotations say what Kotlin sees in all classes of the package.
            if (isClass && visible.length > 0) types.add(typeLine(file.getKey(), visible, isLoose(bytes) || file.getKey().endsWith("package-info.class") ? "loose" : "class"));
            // In Kotlin, `getName()` of a Java class is also `name`, and Kotlin doesn't notice when that changes.
            if (isClass && !new String(bytes, StandardCharsets.ISO_8859_1).contains("Lkotlin/Metadata;")) getters.add(outline(bytes, "(get|set|is)[^a-z].*"));
        }
        if (seen == null) return true;
        try (KotlinToolchains.BuildSession session = kotlin.createBuildSession()) {
            snapshot(JvmPlatformToolchain.from(kotlin), session, r.dest, snap);
        }
        all.add(Files.readAllBytes(snap));
        write(Path.of(r.dest + ".types"), String.join("\n", types).getBytes(StandardCharsets.UTF_8));
        write(Path.of(r.dest + ".getters"), hash(getters.toArray(byte[][]::new)).getBytes(StandardCharsets.UTF_8));
        write(seen, hash(all.toArray(byte[][]::new)).getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /** What plugins such as Hilt's make of these classes, for the ones that they change. */
    @SuppressWarnings("unchecked")
    static Map<String, Callable<byte[]>> change(Request plugins, Map<String, Callable<byte[]>> classes, List<String> folders, Path work) throws Exception {
        Path temporary = Files.createTempDirectory(work, "changes");
        var changed = (Map<String, byte[]>) own(plugins, temporary).getMethod("change", Map.class, Map.class, List.class, Path.class)
            .invoke(null, plugins.settings, classes, folders.stream().map(File::new).toList(), temporary);
        delete(temporary);
        Map<String, Callable<byte[]>> all = new HashMap<>();
        changed.forEach((name, bytes) -> all.put(name, () -> bytes));
        return all;
    }

    /**
     * A class without what is inside of its methods, the private methods that Kotlin makes of that, and its place in a file. It has the other
     * private members, because code generators look at their annotations. Kotlin keeps those of a property on a method of their own. Empty for
     * a class that has no name. With {@code only}, just the methods with such names that aren't private.
     */
    static byte[] outline(byte[] type, String only) {
        ClassWriter out = new ClassWriter(0);
        boolean[] named = {true};
        new ClassReader(type).accept(new ClassVisitor(Opcodes.ASM9, out) {
            @Override public void visitSource(String file, String more) {}
            @Override public void visitOuterClass(String owner, String method, String type) { named[0] = false; }
            // Kotlin's note for debuggers, with the number of lines in the file.
            @Override public AnnotationVisitor visitAnnotation(String name, boolean visible) {
                return name.equals("Lkotlin/jvm/internal/SourceDebugExtension;") ? null : super.visitAnnotation(name, visible);
            }
            @Override public FieldVisitor visitField(int access, String name, String type, String signature, Object value) {
                return !only.isEmpty() ? null : super.visitField(access, name, type, signature, value);
            }
            @Override public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] exceptions) {
                boolean isPrivate = (access & Opcodes.ACC_PRIVATE) != 0;
                return isPrivate && name.contains("$") && !name.endsWith("$annotations") || !only.isEmpty() && (isPrivate || !name.matches(only)) ? null : super.visitMethod(access, name, type, signature, exceptions);
            }
        }, ClassReader.SKIP_CODE);
        return named[0] ? out.toByteArray() : new byte[0];
    }

    /**
     * A class, a hash of it, a number for every name in it, some of which are those of the classes that it mentions, and what kind it is.
     * Only numbers, because a text in it can be a secret. If two names have the same one, that only means more work.
     */
    static String typeLine(String file, byte[] type, String kind) throws Exception {
        Set<Integer> names = new TreeSet<>();
        ClassReader reader = new ClassReader(type);
        for (int i = 1; i < reader.getItemCount(); i++) {
            int at = reader.getItem(i);
            // A text. The names in it can be part of a signature, as in `Ljava/util/List<Lone/One;>;`.
            if (at == 0 || type[at - 1] != 1) continue;
            for (String part : new DataInputStream(new ByteArrayInputStream(type, at, type.length - at)).readUTF().split("[.;:<>\\[]")) {
                // Simple types can come first, as in `(IILone/One;)`, or the sign of a type parameter.
                names.add(part.hashCode());
                names.add(part.replaceFirst("^[-+*^()BCDFIJSZV]*L", "").hashCode());
            }
        }
        return file.replace(".class", "") + "\t" + hash(type) + "\t" + names.stream().map(String::valueOf).collect(Collectors.joining(" ")) + "\t" + kind;
    }

    /** The same for a class of an {@code R}, but with the names of its resources. */
    static String resourceLine(String file, byte[] type) throws Exception {
        Set<String> names = new TreeSet<>();
        new ClassReader(type).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public FieldVisitor visitField(int access, String name, String type, String signature, Object value) {
                names.add(name);
                return null;
            }
        }, ClassReader.SKIP_CODE);
        return file.replace(".class", "") + "\t" + hash(type) + "\t" + String.join(" ", names) + "\tresource";
    }

    /** The classes that changed between these lines, and those that mention one of them, and so on. */
    static Set<String> affected(List<String> old, List<String> now) {
        Set<String> all = new LinkedHashSet<>(old), same = new HashSet<>(old), found = new TreeSet<>();
        all.addAll(now);
        same.retainAll(new HashSet<>(now));
        Map<String, Set<String>> users = new HashMap<>();
        Deque<String> todo = new ArrayDeque<>();
        for (String line : all) {
            String[] parts = line.split("\t", -1);
            // The classes of an `R` mention each other too, but only because they are in the same place.
            if (!parts[3].equals("resource")) for (String name : parts[2].split(" ")) users.computeIfAbsent(name, n -> new HashSet<>()).add(parts[0]);
            if (!same.contains(line)) todo.add(parts[0]);
        }
        while (!todo.isEmpty()) {
            String name = todo.remove();
            if (found.add(name)) todo.addAll(users.getOrDefault(String.valueOf(name.hashCode()), Set.of()));
        }
        return found;
    }

    /** The names of the resources that are only in one of the two. */
    static Set<String> moved(List<String> old, List<String> now) {
        Set<String> before = resources(old), after = resources(now);
        return Stream.concat(before.stream().filter(r -> !after.contains(r)), after.stream().filter(r -> !before.contains(r))).map(r -> r.replaceAll(".*/", "")).collect(Collectors.toSet());
    }

    /** All the resources in these lines, each after its class. */
    static Set<String> resources(List<String> types) {
        return types.stream().map(line -> line.split("\t", -1)).filter(p -> p[3].equals("resource") && !p[2].isEmpty()).flatMap(p -> Stream.of(p[2].split(" ")).map(name -> p[0] + "/" + name)).collect(Collectors.toSet());
    }

    /**
     * Whether code can use one of the classes in {@code found}. Every way to one starts with a name in the code, of a class that is or
     * mentions it, or of something outside of classes. Those with the names of resources don't count, because what they have are only numbers.
     */
    static boolean canUse(List<Path> sources, Set<String> found, List<String> types) throws IOException {
        Set<String> names = new TreeSet<>();
        for (String line : types) {
            String[] parts = line.split("\t", -1);
            if (!found.contains(parts[0]) || parts[3].equals("resource")) continue;
            if (parts[3].equals("loose")) return true;
            names.add(parts[0].replaceAll(".*[/$]", ""));
        }
        for (Path source : names.isEmpty() ? List.<Path>of() : sources) if (names.stream().anyMatch(Files.readString(source)::contains)) return true;
        return false;
    }

    /** Adds the app's resources to its assets, for tests with Robolectric. */
    static boolean join(Request r) throws IOException {
        Path file = r.dest.resolveSibling(r.dest.getFileName() + ".new");
        Files.copy(Path.of(r.setting("assets")), file, StandardCopyOption.REPLACE_EXISTING);
        try (ZipArchive zip = new ZipArchive(file)) {
            ZipSource resources = new ZipSource(Path.of(r.setting("resources")));
            for (String name : resources.entries().keySet()) resources.select(name, name);
            zip.add(resources);
        }
        Files.move(file, r.dest, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    /** Adds what the Hilt plugin generates to the Java files to compile. */
    static boolean aggregate(Request r, BufferedWriter out) throws Exception {
        Path trees = r.work.resolveSibling("trees"), code = r.work.resolveSibling("code");
        for (Path folder : List.of(trees, code)) {
            delete(folder);
            Files.createDirectories(folder);
        }
        List<File> found = new ArrayList<>(), all = r.settings.get("classes").stream().map(File::new).toList();
        // Hilt itself only looks into jars, not into the folders of the other modules.
        List<String> modules = r.settings.get("aggregated").stream().filter(entry -> Files.isDirectory(Path.of(entry))).toList();
        for (String entry : Stream.concat(modules.stream(), r.settings.get("classes").stream()).toList()) {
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
        Path running = r.work.resolveSibling("running"), last = r.work.resolveSibling("types.txt");
        boolean full = r.full || Files.exists(running) || !Files.exists(last);
        // The classes with the names of the app's resources and those of the other modules, as they are now.
        List<String> types = new ArrayList<>();
        for (Path entry : r.own) {
            Path known = Path.of(entry + ".types");
            if (Files.exists(known)) types.addAll(Files.readAllLines(known));
            else for (var file : files(entry).entrySet()) if (file.getKey().endsWith(".class")) types.add(resourceLine(file.getKey(), file.getValue().call()));
        }
        List<String> old = full ? List.of() : Files.readAllLines(last);
        Set<String> affected = affected(old, types);
        // KSP only finds the code that names one of them, and not what gets its type from a function or has another name for it.
        full = full || canUse(r.sources, affected, old) || canUse(r.sources, affected, types);
        // Nor code with the name of a resource that wasn't there last time or isn't now, such as `val title = R.string.title`, which had no type.
        Set<String> moved = full ? Set.of() : moved(old, types);
        for (Path source : moved.isEmpty() ? List.<Path>of() : r.sources) {
            if (r.modified.contains(source.toFile())) continue;
            if (Stream.of(Files.readString(source).split("[^\\p{javaJavaIdentifierPart}]|\\p{Sc}")).anyMatch(moved::contains)) r.modified.add(source.toFile());
        }
        Files.writeString(running, "");
        if (full) delete(r.work);
        // KSP puts back what is still good from its own copies.
        delete(r.dest);
        // Gradle doesn't run it for a module without code either. The next run is a full one.
        if (r.sources.isEmpty()) return Files.createDirectories(r.dest) != null;

        if (!r.ksp.equals(kspJars)) {
            kspLoader = new URLClassLoader(urls(r.ksp), ClassLoader.getPlatformClassLoader());
            kspJars = r.ksp;
        }
        Class<?> builderType = kspLoader.loadClass("com.google.devtools.ksp.processing.KSPJvmConfig$Builder");
        Object builder = builderType.getConstructor().newInstance();
        r.settings.putIfAbsent("SourceRoots", List.of());
        r.settings.put("CachesDir", List.of(r.work.toString()));
        r.settings.put("OutputBaseDir", List.of(r.dest.toString()));
        for (String kind : List.of("Kotlin", "Java", "Class", "Resource")) {
            String folder = Map.of("Class", "classes", "Resource", "resources").getOrDefault(kind, kind.toLowerCase());
            r.settings.put(kind + "OutputDir", List.of(r.dest.resolve(folder).toString()));
        }
        if (!full) {
            r.settings.put("ModifiedSources", r.modified.stream().map(File::getPath).toList());
            r.settings.put("RemovedSources", r.removed.stream().map(File::getPath).toList());
            r.settings.put("ChangedClasses", affected.stream().map(name -> name.replaceAll("[/$]", ".")).toList());
        }
        for (var setting : r.settings.entrySet()) {
            Method setter = null;
            for (Method m : builderType.getMethods()) if (m.getName().equals("set" + setting.getKey())) setter = m;
            if (setter == null) throw new NoSuchMethodException("this version of KSP has no setting " + setting.getKey());
            setter.invoke(builder, value(setter.getGenericParameterTypes()[0], setting.getValue()));
        }
        ByteArrayOutputStream config = new ByteArrayOutputStream();
        new ObjectOutputStream(config).writeObject(builderType.getMethod("build").invoke(builder));

        // KSP remembers which files were in a jar, but the jar may be a new one by now.
        Object kept = kspLoader.loadClass("ksp.org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment").getField("Companion").get(null);
        kept.getClass().getMethod("disposeApplicationEnvironment").invoke(kept);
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
                Files.write(last, types);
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
                for (Path old : files.filter(f -> f.getFileName().toString().startsWith("new")).toList()) delete(old);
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
        Set<String> twice = new TreeSet<>();
        for (String entry : r.settings.get("classes")) add(classes, others, twice, excludes, entry);

        // Everything in `work` is named after the hash of what it was made from, so nothing there can be out of date.
        Files.createDirectories(r.work);
        if (r.settings.containsKey("changes")) {
            Request plugins = Request.read(new BufferedReader(new StringReader(Files.readString(Path.of(r.setting("changes"))) + "go\n")));
            plugins.settings.put("code", r.settings.get("code"));
            classes.putAll(change(plugins, classes, r.settings.get("classes"), r.work));
        }
        // Those of the other modules are finished.
        Set<String> own = Set.copyOf(classes.keySet());
        for (String entry : r.settings.getOrDefault("module", List.of())) add(classes, others, twice, excludes, entry);
        for (String name : Files.readAllLines(Path.of(r.setting("theirs")))) if (classes.containsKey(name) && !own.contains(name)) throw new IOException("the app has two files " + name);
        for (String name : ZipArchive.listEntries(Path.of(r.setting("base"))).keySet()) if (others.containsKey(name)) twice.add(name);
        if (!twice.isEmpty()) {
            out.write("more than one part of the app has these files: " + String.join(", ", twice) + "\n");
            // Gradle has rules for them, such as putting lists of services together. So it gets to make the modules that have one.
            if (r.settings.containsKey("module")) write(Path.of(r.setting("clash")), String.join(", ", twice).getBytes(StandardCharsets.UTF_8));
            return false;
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

    static void add(Map<String, Callable<byte[]>> classes, Map<String, Callable<byte[]>> others, Set<String> twice, List<PathMatcher> excludes, String entry) throws IOException {
        for (var file : files(Path.of(entry)).entrySet()) {
            String name = file.getKey();
            boolean isClass = name.endsWith(".class");
            if (!isClass && excludes.stream().anyMatch(e -> e.matches(Path.of("/" + name)))) continue;
            if ((isClass ? classes : others).put(name, file.getValue()) == null) continue;
            if (isClass) throw new IOException("the app has two files " + name);
            twice.add(name);
        }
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

    /** Writes down the names of the classes with unit tests, which Gradle also finds without loading them. */
    static boolean find(Request r) throws Exception {
        Map<String, Boolean> known = new HashMap<>(Map.of("junit/framework/TestCase", true, "groovy/util/GroovyTestCase", true, "groovy/test/GroovyTestCase", true));
        Set<String> found = new TreeSet<>();
        try (URLClassLoader path = new URLClassLoader(urls(r.settings.get("path").stream().map(File::new).toList()), null)) {
            for (String folder : r.settings.get("tests")) for (var file : files(Path.of(folder)).entrySet()) {
                String name = file.getKey();
                if (!name.endsWith(".class") || name.matches(".*\\$\\d+\\.class")) continue;
                if (isTest(file.getValue().call(), false, known, path)) found.add(name.substring(0, name.length() - ".class".length()).replace('/', '.'));
            }
        }
        write(r.dest, String.join("\n", found).getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /** Whether a class, or one that it extends, has tests. As a {@code base} of another, it can be one that JUnit can't run on its own. */
    static boolean isTest(byte[] type, boolean base, Map<String, Boolean> known, URLClassLoader path) throws IOException {
        ClassReader reader = new ClassReader(type);
        boolean[] isTest = {false}, isAlone = {(reader.getAccess() & Opcodes.ACC_ABSTRACT) == 0};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visitInnerClass(String name, String outer, String inner, int access) {
                if (name.equals(reader.getClassName()) && (access & Opcodes.ACC_STATIC) == 0) isAlone[0] = false;
            }
            @Override public AnnotationVisitor visitAnnotation(String name, boolean visible) {
                isTest[0] |= name.equals("Lorg/junit/runner/RunWith;");
                return null;
            }
            @Override public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public AnnotationVisitor visitAnnotation(String name, boolean visible) {
                        isTest[0] |= name.equals("Lorg/junit/Test;");
                        return null;
                    }
                };
            }
        }, ClassReader.SKIP_CODE);
        String parent = reader.getSuperName();
        if (!base && !isAlone[0]) return false;
        if (isTest[0] || parent == null) return isTest[0];
        // Not in Java's own classes, which can be too new to read here.
        if (!known.containsKey(parent)) try (InputStream file = path.findResource(parent + ".class") == null ? null : path.getResourceAsStream(parent + ".class")) {
            known.put(parent, file != null && isTest(file.readAllBytes(), true, known, path));
        }
        return known.get(parent);
    }

    static String hash(byte[]... parts) throws GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (byte[] part : parts) digest.update(part);
        return HexFormat.of().formatHex(digest.digest(), 0, 16);
    }

    static DiagnosticsHandler messages(BufferedWriter out) {
        return new DiagnosticsHandler() {
            @Override public void error(Diagnostic d) { print("e: ", d); }
            // Gradle doesn't show either that D8 wasn't given the libraries, which it only needs for Android versions before 7.
            @Override public void warning(Diagnostic d) { if (!(d instanceof InterfaceDesugarMissingTypeDiagnostic)) print("w: ", d); }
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
