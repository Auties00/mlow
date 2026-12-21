package com.github.auties00.mlow.testkit;

import com.github.auties00.mlow.MlowEncoder;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.StringEntry;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Counts the bytes a round of codec calls allocates on the calling thread once warm, the measure of the allocation
 * tests.
 *
 * <p>{@link #measure} runs the round three times to warm it, then {@link #prepare prepares} the codec's classes and the
 * test's for compilation, then counts the bytes allocated over one more round, through the {@code ThreadMXBean}. One
 * round is measured; any byte it allocates fails the test.
 */
public final class AllocationRound {
    private static final int WARM_ROUNDS = 3;

    /** The string constants of the prepared classes, interned and kept reachable. */
    private static final Set<String> INTERNED = new HashSet<>();

    private AllocationRound() {
    }

    /**
     * Warms a round, prepares the codec's classes and the test's, and measures one more round.
     *
     * @param test the class of the test, or a class nested in it: the classes of its nest run the round
     * @param round the round of codec calls, the same work each time it runs
     * @return the bytes allocated on the calling thread over the measured round
     */
    public static long measure(Class<?> test, Runnable round) {
        var threads = threads();
        for (var i = 0; i < WARM_ROUNDS; i++) {
            round.run();
        }
        prepare(test);
        var id = Thread.currentThread().threadId();
        var before = threads.getThreadAllocatedBytes(id);
        round.run();
        return threads.getThreadAllocatedBytes(id) - before;
    }

    /**
     * Returns the {@code ThreadMXBean}, asserting that it counts the bytes each thread allocates.
     *
     * @return the bean
     */
    public static com.sun.management.ThreadMXBean threads() {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "per-thread allocation counting");
        return threads;
    }

    /**
     * Does on the calling thread the work HotSpot does there when it first queues a method of a class for C2: interns
     * the string constants of the codec's classes and of the classes in the nest of {@code test}, and loads the classes
     * their methods' signatures name. No class is initialized.
     *
     * @param test the class of the test, or a class nested in it
     */
    public static void prepare(Class<?> test) {
        // CompileBroker::compile_method resolves every string constant of the method's class and loads its signature's
        // classes on the thread whose calls made the method hot: a String and its byte[] for each constant no call has
        // resolved yet (an exception's message), in whichever round compilation timing puts the first C2 request.
        // With the strings interned beforehand, resolving a constant finds the interned String and allocates nothing.
        var classes = codecClasses();
        classes.addAll(List.of(test.getNestHost().getNestMembers()));
        for (var type : classes) {
            var resource = type.getName().replace('.', '/') + ".class";
            try (var in = type.getClassLoader().getResourceAsStream(resource)) {
                assertNotNull(in, resource);
                for (var entry : ClassFile.of().parse(in.readAllBytes()).constantPool()) {
                    if (entry instanceof StringEntry string) {
                        INTERNED.add(string.stringValue().intern());
                    }
                }
            } catch (IOException e) {
                throw new AssertionError(resource, e);
            }
            type.getDeclaredMethods();
            type.getDeclaredConstructors();
        }
    }

    /** Loads, without initializing, every class of the codec, from its class directory or jar. */
    private static List<Class<?>> codecClasses() {
        var loader = MlowEncoder.class.getClassLoader();
        var classes = new ArrayList<Class<?>>();
        try {
            var location = Path.of(MlowEncoder.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            try (var jar = Files.isDirectory(location) ? null : FileSystems.newFileSystem(location)) {
                var root = jar == null ? location : jar.getPath("/");
                try (var files = Files.walk(root)) {
                    for (var file : (Iterable<Path>) files::iterator) {
                        var name = root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), ".");
                        if (name.endsWith(".class") && !name.endsWith("module-info.class")
                                && !name.endsWith("package-info.class") && !name.startsWith("META-INF")) {
                            classes.add(Class.forName(name.substring(0, name.length() - 6), false, loader));
                        }
                    }
                }
            }
        } catch (URISyntaxException | IOException | ClassNotFoundException e) {
            throw new AssertionError("the codec's classes", e);
        }
        assertTrue(classes.contains(MlowEncoder.class), "the codec's classes");
        return classes;
    }
}
