import dagger.hilt.android.plugin.task.AggregateDepsTask;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;

/** Does what the main task of the Hilt plugin does, with its own code. Compiled together with {@link Transform}. */
public final class Hilt {
    /** Writes Java files into {@code dest} from which Hilt's annotation processor makes the app's components. {@code classes} are the app's own. */
    public static void aggregate(Map<String, List<String>> settings, List<File> classes, Path dest) {
        List<File> all = new ArrayList<>(settings.getOrDefault("aggregated", List.of()).stream().map(File::new).toList());
        all.addAll(classes);
        Map<String, Object> parameters = Map.of(
            "getCompileClasspath", Transform.fake(ConfigurableFileCollection.class, Map.of("iterator", all)),
            "getAsmApiVersion", Transform.property(Property.class, Integer.valueOf(settings.get("api").get(0))),
            "getOutputDir", Transform.property(DirectoryProperty.class, Transform.fake(Directory.class, Map.of("getAsFile", dest.toFile()))),
            "getTestEnvironment", Transform.property(Property.class, false),
            "getCrossCompilationRootValidationDisabled", Transform.property(Property.class, settings.get("unvalidated").get(0).equals("true")));
        new AggregateDepsTask.WorkerAction() {
            @Override public AggregateDepsTask.Parameters getParameters() { return Transform.fake(AggregateDepsTask.Parameters.class, parameters); }
        }.execute();
    }
}
