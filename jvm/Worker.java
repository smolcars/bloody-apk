import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * Keeps the Kotlin compiler loaded between builds. Args: SOCKET SNAPSHOT_DIR IMPL_CLASSPATH.
 *
 * <p>A request is "key<TAB>value" lines ending with "go". The reply is compiler output, then one line starting with NUL
 * that says "ok" or "fail".
 */
public final class Worker {
    static final long IDLE_MS = 60 * 60 * 1000;

    public static void main(String[] args) throws Exception {
        Path socket = Path.of(args[0]);
        Path snapshots = Files.createDirectories(Path.of(args[1]));
        List<Path> impl = new ArrayList<>();
        for (String entry : args[2].split(File.pathSeparator)) impl.add(Path.of(entry));
        KotlinToolchains kotlin = KotlinToolchains.loadImplementation(impl);

        Files.deleteIfExists(socket);
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX); Selector selector = Selector.open()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            server.configureBlocking(false);
            server.register(selector, SelectionKey.OP_ACCEPT);
            while (selector.select(IDLE_MS) > 0) {
                selector.selectedKeys().clear();
                try (SocketChannel client = server.accept()) {
                    if (client != null) serve(kotlin, snapshots, client);
                } catch (IOException e) {
                    System.err.println("client went away: " + e);
                }
            }
        }
        // The socket stays: a new worker may have replaced it already, and `bloody` cleans up dead ones.
    }

    static void serve(KotlinToolchains kotlin, Path snapshots, SocketChannel client) throws IOException {
        client.configureBlocking(true);
        BufferedReader in = new BufferedReader(Channels.newReader(client, StandardCharsets.UTF_8));
        BufferedWriter out = new BufferedWriter(Channels.newWriter(client, StandardCharsets.UTF_8));
        Request request = Request.read(in);
        if (request == null) return;
        boolean ok = false;
        try {
            ok = compile(kotlin, snapshots, request, out);
        } catch (Exception | LinkageError e) {
            e.printStackTrace();
            out.write("e: worker failed: " + e + "\n");
        }
        out.write("\0" + (ok ? "ok" : "fail") + "\n");
        out.flush();
    }

    static final class Request {
        Path dest, work;
        boolean full;
        final List<String> args = new ArrayList<>();
        final List<Path> sources = new ArrayList<>();
        /** In classpath order: when two entries hold the same class, the first one wins. */
        final Map<Path, ClassSnapshotGranularity> classpath = new LinkedHashMap<>();
        final List<File> modified = new ArrayList<>(), removed = new ArrayList<>();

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
                    case "full" -> r.full = true;
                    case "arg" -> r.args.add(value);
                    case "src" -> r.sources.add(Path.of(value));
                    case "lib" -> r.classpath.putIfAbsent(Path.of(value), ClassSnapshotGranularity.CLASS_LEVEL);
                    case "own" -> r.classpath.putIfAbsent(Path.of(value), ClassSnapshotGranularity.CLASS_MEMBER_LEVEL);
                    case "mod" -> r.modified.add(new File(value));
                    case "del" -> r.removed.add(new File(value));
                    default -> throw new IOException("bad request line: " + line);
                }
            }
            return null;
        }
    }

    static boolean compile(KotlinToolchains kotlin, Path cache, Request r, BufferedWriter out) throws Exception {
        JvmPlatformToolchain jvm = JvmPlatformToolchain.from(kotlin);
        Files.createDirectories(r.dest);
        Files.createDirectories(r.work);
        // Left behind by a compile that was killed partway, or that lost a source file while it ran. Either can leave
        // classes that the compiler has no record of, so only a full compile clears them out.
        Path running = r.work.resolveSibling("running");
        boolean full = r.full || Files.exists(running);
        if (full && !r.full) out.write("the last compile didn't finish cleanly, so everything is recompiled\n");
        Files.writeString(running, "");
        try (KotlinToolchains.BuildSession session = kotlin.createBuildSession()) {
            List<Path> snapshots = new ArrayList<>();
            for (var e : r.classpath.entrySet()) snapshots.add(snapshot(session, jvm, cache, e.getKey(), e.getValue()));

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
            boolean kept = r.sources.stream().allMatch(Files::exists);
            if (!kept) out.write("e: a source file disappeared while it was being compiled; run it again\n");
            else if (ok || result == CompilationResult.COMPILATION_ERROR) Files.delete(running);
            return ok && kept;
        }
    }

    /** A summary of one classpath entry's ABI, which tells the compiler what a changed library affects. */
    static Path snapshot(KotlinToolchains.BuildSession session, JvmPlatformToolchain jvm, Path cache, Path entry, ClassSnapshotGranularity detail) throws Exception {
        String stamp = Files.isDirectory(entry) ? "dir" : new TreeMap<>(Files.readAttributes(entry, "unix:ctime,ino,size")).toString();
        byte[] key = MessageDigest.getInstance("SHA-256").digest((entry + "|" + stamp + "|" + detail).getBytes(StandardCharsets.UTF_8));
        Path file = cache.resolve(HexFormat.of().formatHex(key, 0, 16) + ".snap");
        // A directory's own timestamp says nothing about the classes inside it, so redo those every time.
        if (!Files.exists(file) || Files.isDirectory(entry)) {
            var op = jvm.classpathSnapshottingOperationBuilder(entry);
            op.set(JvmClasspathSnapshottingOperation.GRANULARITY, detail);
            Path temp = Files.createTempFile(cache, "new", ".tmp");
            session.executeOperation(op.build()).saveSnapshot(temp.toFile());
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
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
