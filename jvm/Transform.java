import com.android.build.api.instrumentation.AsmClassVisitorFactory;
import com.android.build.api.instrumentation.FramesComputationMode;
import com.android.build.gradle.internal.instrumentation.AsmInstrumentationManager;
import com.android.build.gradle.internal.instrumentation.ClassesDataCache;
import com.android.build.gradle.internal.instrumentation.ClassesHierarchyResolver;
import com.android.build.gradle.internal.instrumentation.InstrumentationIssueHandler;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import org.gradle.api.provider.Property;

/**
 * Changes compiled classes the way that Gradle plugins such as Hilt's ask for, with their own code and that of the Android plugin. The worker
 * compiles this file itself, against the versions that the project uses, together with a class {@code Visitors} that knows those plugins.
 */
public final class Transform {
    /**
     * The classes that a plugin changed. {@code folders} is where all of the app's classes are.
     * shortcut: a plugin other than Hilt's gets to see all classes in every build, remember what it answered if that gets slow.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, byte[]> change(Map<String, List<String>> settings, Map<String, Callable<byte[]>> classes, List<File> folders, Path work) throws Exception {
        Map<String, byte[]> changed = new HashMap<>();
        ClassesDataCache cache = new ClassesDataCache();
        boolean hilt = settings.get("visitor").equals(List.of("dagger.hilt.android.plugin.transform.AndroidEntryPointClassVisitor$Factory"));
        try (cache; InstrumentationIssueHandler issues = new InstrumentationIssueHandler()) {
            ClassesHierarchyResolver known = new ClassesHierarchyResolver.Builder(cache).addProjectSources(folders)
                .addDependenciesSources(settings.get("hierarchy").stream().map(File::new).toList()).build();
            int api = Integer.parseInt(settings.get("api").get(0));
            List<AsmClassVisitorFactory<?>> visitors = Visitors.all(() -> (Property<Integer>) property(Property.class, api));
            try (var plugins = new AsmInstrumentationManager(visitors, api, known, issues, FramesComputationMode.valueOf(settings.get("frames").get(0)), Set.of(), List.of())) {
                for (var c : classes.entrySet()) {
                    byte[] bytes = c.getValue().call();
                    // Hilt looks closer. This only saves it from looking at everything.
                    if (hilt && !new String(bytes, StandardCharsets.ISO_8859_1).contains("Ldagger/hilt/android/")) continue;
                    // The Android plugin takes the class's name from that of the file.
                    Path in = work.resolve(Path.of(c.getKey()).getFileName()), out = work.resolve("out");
                    Files.write(in, bytes);
                    plugins.instrumentModifiedFile(in.toFile(), out.toFile(), c.getKey());
                    changed.put(c.getKey(), Files.readAllBytes(out));
                    Files.delete(in);
                }
            }
        }
        return changed;
    }

    static <T> T property(Class<T> type, Object value) { return fake(type, Map.of("get", value, "getOrNull", value, "getOrElse", value)); }

    /** Gradle's own objects only exist inside of Gradle. This one answers what a plugin asks. */
    static <T> T fake(Class<T> type, Map<String, Object> answers) {
        return type.cast(Proxy.newProxyInstance(Transform.class.getClassLoader(), new Class<?>[] {type}, (self, method, arguments) -> {
            if (!answers.containsKey(method.getName())) throw new UnsupportedOperationException("bloody doesn't know this version of a Gradle plugin, which asks for " + method);
            Object answer = answers.get(method.getName());
            return answer instanceof List<?> list ? list.iterator() : answer;
        }));
    }
}
