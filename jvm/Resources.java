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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

/**
 * Makes an app's resources from scratch, with the same code as the Android plugin and in the same order. The worker compiles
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
                SymbolIo.writeRDef(ResourceDirectoryParser.parseResourceSourceSetDirectory(merged.toFile(), IdProvider.Companion.constant(), platform, "local", true, LOG), file);
                return SymbolIo.readRDef(file);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });

        SymbolTable own;
        try {
            link(settings, work);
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

    static void link(Map<String, List<String>> settings, Path work) throws Exception {
        Path merged = Files.createDirectories(work.resolve("merged"));
        Compiler compiler = new Compiler();
        merge(settings, true, merged, compiler);
        List<List<String>> commands = compiler.finish();
        List<String> link = new ArrayList<>(List.of("link"));
        // The arguments name the folder `new`, but each request has another one.
        for (String arg : settings.get("link")) link.add(arg.replace(work.resolveSibling("new") + "/", work + "/"));
        // `aapt2` decides by the order of these, and the app's own come after those of its libraries.
        try (var files = Files.list(merged)) {
            for (String file : Stream.concat(files, compiler.later.stream()).map(Path::toString).sorted().toList()) link.addAll(List.of("-R", file));
        }
        commands.add(link);
        aapt2(one(settings, "aapt2"), commands, work);
    }

    static String one(Map<String, List<String>> settings, String name) {
        return settings.get(name).get(0);
    }

    static void merge(Map<String, List<String>> settings, boolean libraries, Path out, ResourceCompilationService compiler) throws Exception {
        ResourceMerger merger = new ResourceMerger(Integer.parseInt(one(settings, "min")));
        List<ResourceSet> sets = new ArrayList<>();
        for (String line : settings.get("folders")) {
            String[] parts = line.split("\t");
            boolean library = parts[1].equals("true");
            if (library && !libraries) continue;
            ResourceSet set = new ResourceSet(parts[0], ResourceNamespace.RES_AUTO, null, true, null);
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

    /** Compiles like the plugin does: XML and most images with its own compiler, and what that can't do with `aapt2`. */
    static final class Compiler implements ResourceCompilationService {
        final List<CompileResourceRequest> requests = new ArrayList<>();
        final List<Path> later = new ArrayList<>();

        @Override
        public void submitCompile(CompileResourceRequest request) {
            requests.add(request);
        }

        @Override
        public File compileOutputFor(CompileResourceRequest request) {
            return new File(request.getOutputDirectory(), Aapt2RenamingConventions.compilationRename(request.getInputFile()));
        }

        /** Returns the commands that are left for `aapt2`. */
        List<List<String>> finish() throws Exception {
            List<List<String>> commands = new ArrayList<>();
            List<CompileResourceRequest> now = new ArrayList<>();
            for (var request : requests) {
                if (ResourceCompiler.canCompileResourceInJvm(request.getInputFile(), request.isPngCrunching())) {
                    now.add(request);
                    continue;
                }
                List<String> command = new ArrayList<>(List.of("compile"));
                command.addAll(AaptV2CommandBuilder.makeCompileCommand(request));
                commands.add(command);
                later.add(compileOutputFor(request).toPath());
            }
            for (Exception failed : now.parallelStream().map(Compiler::compile).filter(e -> e != null).toList()) throw failed;
            return commands;
        }

        static Exception compile(CompileResourceRequest request) {
            try {
                var none = new ResourceCompilerOptions();
                var options = none.copy(null, none.getVisibility(), none.getRequirePngCrunching(), request.isPseudoLocalize(), request.getPartialRFile(), true, none.getVerbose(), request.getSourcePath());
                ResourceCompiler.compileResource(request.getInputFile(), request.getOutputDirectory(), options, new BlameLogger(LOG, source -> source));
                return null;
            } catch (Exception e) {
                return e;
            }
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
