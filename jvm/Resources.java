import com.android.aaptcompiler.BlameLogger;
import com.android.aaptcompiler.ResourceCompiler;
import com.android.aaptcompiler.ResourceCompilerOptions;
import com.android.builder.internal.aapt.v2.Aapt2RenamingConventions;
import com.android.builder.internal.aapt.v2.AaptV2CommandBuilder;
import com.android.builder.symbols.BytecodeRClassWriterKt;
import com.android.builder.symbols.SymbolExportUtils;
import com.android.ide.common.rendering.api.ResourceNamespace;
import com.android.ide.common.resources.CompileResourceRequest;
import com.android.ide.common.resources.CopyToOutputDirectoryResourceCompilationService;
import com.android.ide.common.resources.GeneratedResourceSet;
import com.android.ide.common.resources.MergedResourceWriter;
import com.android.ide.common.resources.MergedResourceWriterRequest;
import com.android.ide.common.resources.NoOpResourcePreprocessor;
import com.android.ide.common.resources.ResourceCompilationService;
import com.android.ide.common.resources.ResourceMerger;
import com.android.ide.common.resources.ResourcePathEncoding;
import com.android.ide.common.resources.ResourceSet;
import com.android.ide.common.symbols.IdProvider;
import com.android.ide.common.symbols.ResourceDirectoryParser;
import com.android.ide.common.symbols.SymbolIo;
import com.android.ide.common.symbols.SymbolTable;
import com.android.ide.common.workers.ExecutorServiceAdapter;
import com.android.utils.StdLogger;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.stream.Collectors;

/**
 * Makes an app's resources without Gradle, with the same code as the Android plugin and in the same order. The worker compiles
 * this file itself, against the version of the plugin that the project uses.
 */
public final class Resources {
    static final StdLogger LOG = new StdLogger(StdLogger.Level.WARNING);

    /**
     * Writes the linked resources and both jars with {@code R} into {@code dest}. With "check", only looks whether they are the ones already
     * there. {@code work} is a folder that only this request uses.
     */
    public static void make(Map<String, List<String>> settings, Path work, Path dest) throws Exception {
        String app = one(settings, "package");
        SymbolTable platform = SymbolIo.readFromAapt(new File(one(settings, "platform")), "android");

        // The app's own names, which is all that its code gets to see.
        var names = CompletableFuture.supplyAsync(() -> {
            try {
                Path merged = Files.createDirectories(work.resolve("names"));
                merge(settings, false, merged, CopyToOutputDirectoryResourceCompilationService.INSTANCE);
                Path file = work.resolve("names.txt");
                SymbolTable found = SymbolTable.builder().tablePackage("local").build();
                for (File folder : List.of(merged.toFile(), new File(one(settings, "graphs")))) found = found.merge(ResourceDirectoryParser.parseResourceSourceSetDirectory(folder, IdProvider.Companion.constant(), platform, "local", true, LOG));
                SymbolIo.writeRDef(found, file);
                return SymbolIo.readRDef(file);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        SymbolTable own;
        try {
            link(settings, work, dest);
        } finally {
            // Never leaves it running, because the next request starts with an empty folder.
            names.exceptionally(e -> null).join();
        }
        try {
            own = names.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }

        SymbolTable all = SymbolIo.readFromAapt(work.resolve("R.txt").toFile(), app);
        List<SymbolTable> tables = new ArrayList<>();
        for (var library : new SymbolIo().loadDependenciesSymbolTables(settings.getOrDefault("symbols", List.of()).stream().map(File::new).toList())) tables.add(library.withValuesFrom(all));
        tables.add(own.rename(app).withValuesFrom(all));
        BytecodeRClassWriterKt.exportToCompiledJava(tables, work.resolve("R.jar"), Boolean.parseBoolean(one(settings, "final")), null, null);
        SymbolExportUtils.processLibraryMainSymbolTable(own, List.of(), app, work.resolve("compile-R.jar").toFile(), null, platform, true, false, IdProvider.Companion.constant());

        for (String name : List.of("linked.ap_", "R.jar", "compile-R.jar")) {
            Path made = work.resolve(name), old = dest.resolve(name);
            // Whatever uses an unchanged one shouldn't have to do its work again.
            if (Files.exists(old) && Files.mismatch(made, old) == -1) continue;
            if (settings.containsKey("check")) throw new IOException(name + " is not the same as Gradle's");
            Files.move(made, old, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /**
     * What a merge found to compile, what it looked at, and the compiled files of the values that it wrote, by the file they had.
     * Only {@code bloody} can tell whether something changed during a request, and so it says which was the last without that.
     */
    record Merged(String request, String read, Path out, List<CompileResourceRequest> requests, Map<File, Path> values) {}

    /** Which compiler this is. Another one gets this class loaded again, and must not use what this one compiled. */
    static final String LOADED = UUID.randomUUID().toString();

    /** The last merge for each {@code dest}. */
    static final Map<Path, Merged> last = new HashMap<>();

    static void link(Map<String, List<String>> settings, Path work, Path dest) throws Exception {
        Path out = Files.createDirectories(work.resolve("merged")), kept = Files.createDirectories(dest.resolve("compiled"));
        String read = read(settings);
        Merged merged = last.remove(dest);
        if (merged == null || !merged.request.equals(one(settings, "settled")) || !merged.read.equals(read) || !merged.values.values().stream().allMatch(Files::exists)) {
            Compiler compiler = new Compiler();
            merge(settings, true, out, compiler);
            merged = new Merged(null, read, out, compiler.requests, new ConcurrentHashMap<>());
        }
        // By the names that Gradle gives them.
        Map<String, Path> files = new ConcurrentSkipListMap<>();
        List<List<String>> commands = compile(merged, work, kept, files);
        List<String> link = new ArrayList<>(List.of("link"));
        // The arguments name the folder `new`, but each request has another one.
        for (String arg : settings.get("link")) link.add(arg.replace(work.resolveSibling("new") + "/", work + "/"));
        // `aapt2` decides by the order of these, and the app's own come after those of its libraries.
        for (Path file : files.values()) link.addAll(List.of("-R", file.toString()));
        try (var graphs = Files.list(Path.of(one(settings, "compiled-graphs")))) {
            for (Path file : graphs.filter(Files::isRegularFile).sorted().toList()) link.addAll(List.of("-R", file.toString()));
        }
        commands.add(link);
        aapt2(one(settings, "aapt2"), commands, work);
        Set<Path> used = Set.copyOf(files.values());
        try (var old = Files.list(kept)) {
            for (Path file : old.filter(f -> !used.contains(f)).toList()) Files.delete(file);
        }
        last.put(dest, new Merged(one(settings, "request"), read, merged.out, merged.requests, merged.values));
    }

    /** Everything that a merge looks at: the settings, which files there are, and what is in those with values. */
    static String read(Map<String, List<String>> settings) throws Exception {
        Set<String> others = Set.of("check", "request", "settled");
        List<String> all = settings.entrySet().stream().filter(e -> !others.contains(e.getKey())).map(Object::toString).collect(Collectors.toList());
        for (String line : settings.get("folders")) {
            for (String folder : line.split("\t")) {
                if (!folder.startsWith("/") || !Files.exists(Path.of(folder))) continue;
                try (var files = Files.walk(Path.of(folder), FileVisitOption.FOLLOW_LINKS)) {
                    for (Path file : files.sorted().toList()) {
                        // A link without a target is no file yet.
                        boolean is = Files.isRegularFile(file), values = is && file.getParent().getFileName().toString().startsWith("values");
                        all.add(file + " " + (values ? hash(Files.readAllBytes(file)) : is));
                    }
                }
            }
        }
        return hash(String.join("\n", all).getBytes(StandardCharsets.UTF_8));
    }

    static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    static String one(Map<String, List<String>> settings, String name) {
        return settings.get(name).get(0);
    }

    /** The plugin's own list of files to leave out. Gradle makes the navigation graphs, because it needs them for the manifest too. */
    static final String IGNORED = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!<dir>navigation";

    static void merge(Map<String, List<String>> settings, boolean libraries, Path out, ResourceCompilationService compiler) throws Exception {
        ResourceMerger merger = new ResourceMerger(Integer.parseInt(one(settings, "min")));
        List<ResourceSet> sets = new ArrayList<>();
        for (String line : settings.get("folders")) {
            String[] parts = line.split("\t");
            boolean library = parts[1].equals("true");
            if (library && !libraries) continue;
            ResourceSet set = new ResourceSet(parts[0], ResourceNamespace.RES_AUTO, null, true, IGNORED);
            set.setFromDependency(library);
            // Everything else in a library is compiled already.
            if (library) set.setAllowedFolderPrefix("values");
            for (int i = 2; i < parts.length; i++) set.addSource(new File(parts[i]));
            ResourceSet generated = new GeneratedResourceSet(set, null);
            set.setGeneratedSet(generated);
            sets.add(generated);
            sets.add(set);
        }
        for (ResourceSet set : sets) {
            set.loadFromFiles(LOG);
            merger.addDataSet(set);
        }
        Path temporary = Files.createDirectories(out.resolveSibling(out.getFileName() + ".tmp"));
        merger.mergeData(new MergedResourceWriter(new MergedResourceWriterRequest(
            new ExecutorServiceAdapter(MoreExecutors.newDirectExecutorService()), out.toFile(), null, null, NoOpResourcePreprocessor.INSTANCE, compiler,
            temporary.toFile(), null, null, Boolean.parseBoolean(one(settings, "pseudo")), Boolean.parseBoolean(one(settings, "crunch")),
            new ResourcePathEncoding.AbsoluteNotRelocatable("only for messages"))), false);
    }

    /**
     * Compiles like the plugin does: XML and most images with its own compiler, unless it already did, and what that can't do with
     * {@code aapt2}. Returns the commands for that.
     */
    static List<List<String>> compile(Merged merged, Path work, Path kept, Map<String, Path> files) throws Exception {
        List<List<String>> commands = new ArrayList<>();
        List<CompileResourceRequest> now = new ArrayList<>();
        for (var request : merged.requests) {
            if (ResourceCompiler.canCompileResourceInJvm(request.getInputFile(), request.isPngCrunching())) {
                now.add(request);
                continue;
            }
            List<String> command = new ArrayList<>(List.of("compile"));
            for (String arg : AaptV2CommandBuilder.makeCompileCommand(request)) command.add(arg.equals(merged.out.toString()) ? work.resolve("merged").toString() : arg);
            commands.add(command);
            String name = Aapt2RenamingConventions.compilationRename(request.getInputFile());
            files.put(name, work.resolve("merged").resolve(name));
        }
        for (Exception failed : now.parallelStream().map(request -> {
            try {
                File input = request.getInputFile();
                Path made = merged.values.get(input);
                if (made == null) made = compile(request, merged.out.getParent(), work, kept);
                if (input.toPath().startsWith(merged.out.getParent())) merged.values.put(input, made);
                files.put(Aapt2RenamingConventions.compilationRename(input), made);
                return null;
            } catch (Exception e) {
                return e;
            }
        }).filter(e -> e != null).toList()) throw failed;
        return commands;
    }

    static Path compile(CompileResourceRequest request, Path merge, Path work, Path kept) throws Exception {
        Path input = request.getInputFile().toPath(), name = input.subpath(input.getNameCount() - 2, input.getNameCount());
        byte[] content = Files.readAllBytes(input);
        // The place of merged values changes every time, and only shows in messages.
        String source = String.valueOf(request.getSourcePath()).replace(merge.toString(), "");
        String key = hash(String.join("\n", LOADED, name.toString(), source, "" + request.isPseudoLocalize(), hash(content)).getBytes(StandardCharsets.UTF_8));
        Path made = kept.resolve(key + ".flat");
        if (Files.exists(made)) return made;
        // A copy, because the file can change before the compiler reads it.
        Path folder = work.resolve("copies").resolve(key), copy = folder.resolve(name);
        Files.createDirectories(copy.getParent());
        Files.write(copy, content);
        var none = new ResourceCompilerOptions();
        var options = none.copy(null, none.getVisibility(), none.getRequirePngCrunching(), request.isPseudoLocalize(), request.getPartialRFile(), true, none.getVerbose(), request.getSourcePath());
        ResourceCompiler.compileResource(copy.toFile(), folder.toFile(), options, new BlameLogger(LOG, from -> from));
        return Files.move(folder.resolve(Aapt2RenamingConventions.compilationRename(copy.toFile())), made, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Only remembers what there is to compile. */
    static final class Compiler implements ResourceCompilationService {
        final List<CompileResourceRequest> requests = new ArrayList<>();

        @Override
        public void submitCompile(CompileResourceRequest request) {
            requests.add(request);
        }

        @Override
        public File compileOutputFor(CompileResourceRequest request) {
            return new File(request.getOutputDirectory(), Aapt2RenamingConventions.compilationRename(request.getInputFile()));
        }

        @Override
        public void close() {}
    }

    /** Runs all commands in one process, which takes them one argument a line because there can be too many for a command line. */
    static void aapt2(String program, List<List<String>> commands, Path work) throws Exception {
        List<String> lines = new ArrayList<>();
        for (var command : commands) {
            lines.addAll(command);
            lines.add("");
        }
        lines.addAll(List.of("quit", "", ""));
        Path input = Files.write(work.resolve("aapt2.txt"), lines);
        Process process = new ProcessBuilder(program, "m").redirectInput(input.toFile()).redirectErrorStream(true).start();
        List<String> output = new String(process.getInputStream().readAllBytes()).lines().toList();
        if (process.waitFor() == 0 && !output.contains("Error") && output.stream().filter("Done"::equals).count() == commands.size()) return;
        throw new IOException(String.join("\n", output.stream().filter(l -> !List.of("Ready", "Done", "Error", "Exiting daemon").contains(l)).toList()));
    }
}
