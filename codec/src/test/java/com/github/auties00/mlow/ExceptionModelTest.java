package com.github.auties00.mlow;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the codec's class files to Smalt's exception model, as Smalt's {@code ExceptionModelTest} holds Smalt's
 * artifacts: mlow declares no throwable of its own, its exported methods declare only Smalt's checked exceptions
 * ({@code MediaException}'s categories and {@link InterruptedException}), every codec call declares
 * {@link InterruptedException} and no construction does, codecs take no callback, and no code catches an unchecked
 * exception to relabel it: a malformed packet is found by explicit validation ("no net").
 *
 * <p>The classes are those of the codec's main output directory, {@code target/classes}; exported means public or
 * protected, in public or protected types, of a package the module exports to every module.
 */
@DisplayName("Exception model")
class ExceptionModelTest {
    private static final Path CLASSES_DIRECTORY = Path.of("target/classes");
    private static final String MEDIA = "com/github/auties00/smalt/exception/MediaException";
    private static final Set<String> CODECS = Set.of("com/github/auties00/mlow/MlowDecoder",
            "com/github/auties00/mlow/MlowEncoder");

    /** Every class, by internal name. */
    private static final Map<String, ClassModel> CLASSES = new HashMap<>();

    /** The packages the module exports to every module, as internal names. */
    private static final Set<String> EXPORTED = new HashSet<>();

    @BeforeAll
    static void read() throws IOException {
        List<Path> files;
        try (Stream<Path> paths = Files.walk(CLASSES_DIRECTORY)) {
            files = paths.filter(path -> path.toString().endsWith(".class")).sorted().toList();
        }
        for (var file : files) {
            var model = ClassFile.of().parse(Files.readAllBytes(file));
            if (file.getFileName().toString().equals("module-info.class")) {
                model.findAttribute(Attributes.module()).orElseThrow().exports().forEach(exports -> {
                    if (exports.exportsTo().isEmpty()) {
                        EXPORTED.add(exports.exportedPackage().name().stringValue());
                    }
                });
            } else {
                CLASSES.put(model.thisClass().asInternalName(), model);
            }
        }
    }

    @Test
    @DisplayName("the classes and the module were read")
    void everything() {
        assertEquals(Set.of("com/github/auties00/mlow"), EXPORTED);
        assertTrue(CLASSES.keySet().containsAll(CODECS), "the codecs were read");
        assertTrue(CLASSES.size() > 100, CLASSES.size() + " classes");
    }

    @Test
    @DisplayName("mlow declares no throwable")
    void noThrowables() throws ClassNotFoundException {
        var throwables = new TreeSet<String>();
        for (var name : CLASSES.keySet()) {
            if (Throwable.class.isAssignableFrom(jdkAncestor(name))) {
                throwables.add(name);
            }
        }
        assertEquals(Set.of(), throwables, "throwables declared by mlow");
    }

    @Test
    @DisplayName("exported methods declare only MediaException's categories and InterruptedException")
    void declared() throws ClassNotFoundException {
        var wrong = new TreeSet<String>();
        for (var method : exportedMethods()) {
            for (var thrown : thrown(method)) {
                if (thrown.equals("java/lang/InterruptedException") || thrown.equals(MEDIA)
                        || thrown.startsWith(MEDIA + "$") && !thrown.startsWith(MEDIA + "$Unsupported$")) {
                    continue;
                }
                // an unchecked type in a throws clause documents; it is no checked exception
                var type = Class.forName(thrown.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                if (!RuntimeException.class.isAssignableFrom(type) && !Error.class.isAssignableFrom(type)) {
                    wrong.add(key(method) + " throws " + thrown);
                }
            }
        }
        assertEquals(Set.of(), wrong, "exported methods declaring other checked exceptions");
    }

    @Test
    @DisplayName("codecs take no callback")
    void noCallbacks() {
        var callbacks = new TreeSet<String>();
        for (var name : CODECS) {
            for (var method : CLASSES.get(name).methods()) {
                if (!method.flags().has(AccessFlag.PUBLIC) && !method.flags().has(AccessFlag.PROTECTED)) {
                    continue;
                }
                for (var parameter : method.methodTypeSymbol().parameterList()) {
                    if (parameter.packageName().equals("java.util.function")) {
                        callbacks.add(key(method) + "(" + parameter.displayName() + ")");
                    }
                }
            }
        }
        assertEquals(Set.of(), callbacks, "codec methods taking a java.util.function callback");
    }

    @Test
    @DisplayName("codec calls declare InterruptedException, constructions do not")
    void interruptible() {
        var calls = 0;
        var wrong = new TreeSet<String>();
        for (var method : exportedMethods()) {
            var owner = method.parent().orElseThrow().thisClass().asInternalName();
            if (!CODECS.contains(owner) || method.flags().has(AccessFlag.STATIC)) {
                continue;
            }
            var name = method.methodName().stringValue();
            var interrupts = thrown(method).contains("java/lang/InterruptedException");
            if (name.equals("<init>")) {
                if (interrupts) {
                    wrong.add(key(method) + method.methodTypeSymbol().displayDescriptor() + " declares it");
                }
            } else if (codecCall(name)) {
                calls++;
                if (!interrupts) {
                    wrong.add(key(method) + method.methodTypeSymbol().displayDescriptor() + " does not declare it");
                }
            }
        }
        assertTrue(calls >= 14, calls + " codec calls");
        assertEquals(Set.of(), wrong, "codec calls and constructions against the interrupt model");
    }

    @Test
    @DisplayName("no code catches an unchecked exception, but the handler javac writes for the tables' "
            + "try-with-resources")
    void noNet() throws ClassNotFoundException {
        // Tables.read closes its resource with try-with-resources, whose handler javac writes as catch Throwable; the
        // tables' loader catches only the IOException of a broken resource.
        var allowed = Set.of("com/github/auties00/mlow/internal/tables/Tables.read catches java/lang/Throwable");
        var nets = new TreeSet<String>();
        for (var model : CLASSES.values()) {
            for (var method : model.methods()) {
                var code = method.code();
                if (code.isEmpty()) {
                    continue;
                }
                for (var handler : code.get().exceptionHandlers()) {
                    if (handler.catchType().isEmpty()) {
                        continue;
                    }
                    var caught = handler.catchType().get().asInternalName();
                    var type = caught.startsWith("com/github/auties00/") ? null
                            : Class.forName(caught.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                    var unchecked = type != null && (RuntimeException.class.isAssignableFrom(type)
                            || Error.class.isAssignableFrom(type) || type == Exception.class
                            || type == Throwable.class);
                    var net = key(method) + " catches " + caught;
                    if (unchecked && !allowed.contains(net)) {
                        nets.add(net);
                    }
                }
            }
        }
        assertEquals(Set.of(), nets, "handlers of unchecked exceptions");
    }

    /**
     * Returns whether a method name is that of a call that codes, as Smalt's model names them: {@code decode},
     * {@code encode}, {@code poll}, {@code finish}, {@code conceal} and {@code recover} and their forms.
     */
    private static boolean codecCall(String name) {
        for (var verb : List.of("decode", "encode", "poll", "finish", "conceal", "recover")) {
            if (name.equals(verb) || name.startsWith(verb) && Character.isUpperCase(name.charAt(verb.length()))) {
                return true;
            }
        }
        return false;
    }

    /** Returns the first superclass of an mlow class that is not one of mlow's classes. */
    private static Class<?> jdkAncestor(String name) throws ClassNotFoundException {
        var current = name;
        while (CLASSES.containsKey(current)) {
            var superclass = CLASSES.get(current).superclass();
            if (superclass.isEmpty()) {
                return Object.class;
            }
            current = superclass.get().asInternalName();
        }
        if (current.startsWith("com/github/auties00/smalt/")) {
            return Class.forName(current.replace('/', '.'), false, ExceptionModelTest.class.getClassLoader());
        }
        return Class.forName(current.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
    }

    /** Returns the public and protected methods and constructors of the exported types. */
    private static List<MethodModel> exportedMethods() {
        var methods = new ArrayList<MethodModel>();
        for (var entry : CLASSES.entrySet()) {
            if (!exportedType(entry.getKey())) {
                continue;
            }
            for (var method : entry.getValue().methods()) {
                var flags = method.flags();
                if ((flags.has(AccessFlag.PUBLIC) || flags.has(AccessFlag.PROTECTED))
                        && !flags.has(AccessFlag.SYNTHETIC) && !flags.has(AccessFlag.BRIDGE)) {
                    methods.add(method);
                }
            }
        }
        return methods;
    }

    /** Returns whether a type is public or protected, and so are the types it is nested in, in an exported package. */
    private static boolean exportedType(String name) {
        var slash = name.lastIndexOf('/');
        if (!EXPORTED.contains(slash < 0 ? "" : name.substring(0, slash))) {
            return false;
        }
        var model = CLASSES.get(name);
        var nested = model.findAttribute(Attributes.innerClasses()).stream()
                .flatMap(attribute -> attribute.classes().stream())
                .filter(info -> info.innerClass().asInternalName().equals(name))
                .findFirst();
        if (nested.isEmpty()) {
            return model.flags().has(AccessFlag.PUBLIC);
        }
        InnerClassInfo info = nested.get();
        var flags = info.flags();
        if (!flags.contains(AccessFlag.PUBLIC) && !flags.contains(AccessFlag.PROTECTED)) {
            return false;
        }
        return info.outerClass().map(outer -> exportedType(outer.asInternalName())).orElse(false);
    }

    private static List<String> thrown(MethodModel method) {
        return method.findAttribute(Attributes.exceptions())
                .map(attribute -> attribute.exceptions().stream().map(entry -> entry.asInternalName()).toList())
                .orElse(List.of());
    }

    private static String key(MethodModel method) {
        return method.parent().orElseThrow().thisClass().asInternalName() + "." + method.methodName().stringValue();
    }
}
