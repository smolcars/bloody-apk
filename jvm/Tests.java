import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.Description;
import org.junit.runner.Request;
import org.junit.runner.RunWith;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runner.notification.RunNotifier;

/**
 * Runs unit tests with the project's own JUnit. Several of these run side by side and each takes the next class that no other has.
 * Args: RESULTS NUMBER, where the folder for the results has the names of the classes in the file {@code classes}.
 * Compiled for Java 11, because the tests can run on an older one than Gradle.
 */
public final class Tests extends RunListener {
    final PrintStream console, results;
    final Set<Description> bad = new HashSet<>(), started = new HashSet<>();
    long begin;

    Tests(PrintStream console, PrintStream results) {
        this.console = console;
        this.results = results;
    }

    public static void main(String[] args) throws Exception {
        Path folder = Path.of(args[0]);
        PrintStream console = System.out;
        // What tests print is only interesting when one fails.
        PrintStream printed = new PrintStream(new FileOutputStream(folder.resolve(args[1] + ".log").toFile()), true);
        System.setOut(printed);
        System.setErr(printed);
        PrintStream results = new PrintStream(new FileOutputStream(folder.resolve(args[1] + ".txt").toFile()), true);
        List<String> classes = Files.readAllLines(folder.resolve("classes"));
        RunNotifier notifier = new RunNotifier();
        notifier.addListener(new Tests(console, results));
        try (FileChannel queue = FileChannel.open(folder.resolve("next"), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            for (int i; (i = next(queue)) < classes.size(); ) {
                results.println("begin\t" + classes.get(i));
                try {
                    Class<?> type = Class.forName(classes.get(i), false, Tests.class.getClassLoader());
                    if (isPart(type)) results.println("part\t" + classes.get(i));
                    else Request.aClass(type).getRunner().run(notifier);
                } catch (LinkageError e) {
                    notifier.fireTestFailure(new Failure(Description.createSuiteDescription(classes.get(i)), e));
                }
                results.println("end\t" + classes.get(i));
            }
        }
        // Tests can leave threads behind.
        System.exit(results.checkError() ? 1 : 0);
    }

    static int next(FileChannel queue) throws IOException {
        try (FileLock lock = queue.lock()) {
            ByteBuffer number = ByteBuffer.allocate(4);
            int next = queue.read(number, 0) == 4 ? number.getInt(0) : 0;
            queue.write(ByteBuffer.allocate(4).putInt(0, next + 1), 0);
            return next;
        }
    }

    /** Whether Gradle leaves it to the outermost class around it, which only runs what is directly inside of that. */
    static boolean isPart(Class<?> type) {
        Class<?> outermost = type;
        while (outermost.getEnclosingClass() != null) outermost = outermost.getEnclosingClass();
        RunWith runner = outermost == type ? null : outermost.getAnnotation(RunWith.class);
        return runner != null && runner.value() == Enclosed.class;
    }

    void note(String result, Description test) {
        results.println(result + "\t" + test.getClassName() + "\t" + String.valueOf(test.getMethodName()).replaceAll("\\s", " ") + "\t" + (System.nanoTime() - begin) / 1_000_000);
    }

    @Override public synchronized void testStarted(Description test) {
        started.add(test);
        begin = System.nanoTime();
    }

    @Override public synchronized void testFinished(Description test) {
        // Not when it was skipped halfway.
        if (started.remove(test)) note(bad.remove(test) ? "failed" : "passed", test);
    }

    @Override public synchronized void testIgnored(Description test) {
        note("skipped", test);
    }

    @Override public synchronized void testAssumptionFailure(Failure failure) {
        if (started.remove(failure.getDescription())) note("skipped", failure.getDescription());
    }

    @Override public synchronized void testFailure(Failure failure) {
        Description test = failure.getDescription();
        // Something around the tests of a class can fail too.
        if (started.contains(test)) bad.add(test);
        else note("failed", test);
        System.err.println("FAILED " + test);
        failure.getException().printStackTrace();
        StringBuilder text = new StringBuilder("FAILED " + test.getClassName() + (test.getMethodName() == null ? "" : "." + test.getMethodName()) + "\n");
        for (Throwable t = failure.getException(); t != null; t = t.getCause()) {
            text.append("    ").append(t == failure.getException() ? "" : "caused by ").append(t).append('\n');
            // Only the project's own code; the rest is in the log.
            Arrays.stream(t.getStackTrace()).filter(Tests::isOwn).limit(5).forEach(line -> text.append("        at ").append(line).append('\n'));
        }
        console.print(text);
        console.flush();
    }

    static boolean isOwn(StackTraceElement line) {
        try {
            var source = Class.forName(line.getClassName(), false, Tests.class.getClassLoader()).getProtectionDomain().getCodeSource();
            return source != null && Files.isDirectory(Path.of(source.getLocation().toURI())) && !line.getClassName().equals("Tests");
        } catch (Exception | LinkageError e) {
            return false;
        }
    }
}
