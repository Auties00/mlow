/* Ports Smalt's test kit (core/src/test/java/.../testkit/CopiedState.java, Smalt 1.0.0). Copyright (c) 2026
   Alessandro Autiero; MIT. Modified for mlow. */
package com.github.auties00.mlow.testkit;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks a {@code copyFrom} method by reflection: a field the method forgets would survive a restore.
 *
 * <p>Smalt's test kit {@code CopiedState}, adapted to mlow's classes: Smalt's walks only Smalt's own types, and mlow's
 * state lives in {@code com.github.auties00.mlow} classes. Every field of the state graph is set to a new value, the
 * state is saved into a second instance, every field is changed again, and the state is restored; then every field must
 * have the value it had at the save. The fields follow Smalt's convention: the elements of a {@code final} array and
 * the fields of a {@code final} object belong to the state, so they are changed in place, while another reference is
 * shared between the copies, so it is replaced. A {@code final} primitive is a constant of the instance.
 *
 * <p>A skipped field is named {@code Owner.field}, {@code Owner} being the declaring class's binary name without its
 * package ({@code PacketDecoder.pcm}, {@code ParameterDecoder$State.x}); the caller states why each is no part of the
 * state (scratch memory written before it is read in every call, an internal checkpoint, a constant the constructor
 * writes). An object reached twice is walked once. An object that both instances hold at the same place, before any
 * change, is a constant every instance shares (a static table): it is neither changed nor checked.
 */
public final class CopiedState {
    private static final List<String> OWN = List.of("com.github.auties00.mlow.", "com.github.auties00.smalt.");

    private final Random random = new Random(7);
    private final Set<String> skipped;
    private final Set<String> skippedSeen = new TreeSet<>();
    private final Map<String, Object> references;
    private final Map<Object, Integer> identities = new IdentityHashMap<>();
    private IdentityHashMap<Object, Boolean> visited;
    /** The objects both instances hold at the same place: shared constants (tables), never changed. */
    private final IdentityHashMap<Object, Boolean> shared = new IdentityHashMap<>();
    /** The field each value path is in, as a skip list names it. */
    private final Map<String, String> owners = new HashMap<>();

    private CopiedState(Set<String> skipped, Map<String, Object> references) {
        this.skipped = skipped;
        this.references = references;
    }

    /**
     * Checks that a copy method copies every field of a state object but the skipped ones.
     *
     * @param live the instance saved, changed and restored
     * @param kept the instance that holds the copy, made with the same arguments
     * @param copyFrom copies the state of its second argument into its first
     * @param skipped the fields that are no part of the state, as {@code Owner.field}; each must exist
     * @param references a value for each field of an object type that is {@code null} in {@code live}, by name
     * @param <T> the type of the state
     * @return the paths of the fields checked
     * @throws IllegalAccessException if a field cannot be read or written
     */
    public static <T> List<String> assertCopiesEveryField(T live, T kept, BiConsumer<T, T> copyFrom,
                                                          Set<String> skipped, Map<String, Object> references)
            throws IllegalAccessException {
        var check = new CopiedState(skipped, new HashMap<>(references));
        check.findShared(live, kept, new IdentityHashMap<>());
        check.change(live);
        var saved = check.values(live);
        copyFrom.accept(kept, live);
        check.change(live);
        var changed = check.values(live);
        var unchanged = new ArrayList<String>();
        for (var entry : saved.entrySet()) {
            if (entry.getValue().equals(changed.get(entry.getKey()))) {
                unchanged.add(entry.getKey());
            }
        }
        assertEquals(Set.of(), check.owners(unchanged), "fields the test could not change");
        copyFrom.accept(live, kept);
        var restored = check.values(live);
        var lost = new ArrayList<String>();
        for (var entry : saved.entrySet()) {
            if (!entry.getValue().equals(restored.get(entry.getKey()))) {
                lost.add(entry.getKey());
            }
        }
        assertEquals(Set.of(), check.owners(lost), () -> "fields of " + live.getClass().getSimpleName()
                + " copyFrom does not copy (" + lost.size() + " values: " + lost.subList(0, StrictMath.min(8,
                lost.size())) + ")");
        var missing = new TreeSet<>(skipped);
        missing.removeAll(check.skippedSeen);
        assertEquals(Set.of(), missing, "skipped fields that the state does not have");
        return List.copyOf(saved.keySet());
    }

    /**
     * Walks two instances made with the same arguments side by side and records the objects they hold at the same
     * place: those are constants shared by every instance (a static table), which the check must neither change, since
     * other tests read them, nor expect copyFrom to copy.
     */
    private void findShared(Object a, Object b, IdentityHashMap<Object, Boolean> seen) throws IllegalAccessException {
        if (a == null || b == null || a.getClass() != b.getClass() || seen.put(a, Boolean.TRUE) != null) {
            return;
        }
        if (a.getClass().isArray()) {
            if (a.getClass().componentType().isPrimitive()) {
                return;
            }
            for (var i = 0; i < StrictMath.min(Array.getLength(a), Array.getLength(b)); i++) {
                pair(Array.get(a, i), Array.get(b, i), seen);
            }
            return;
        }
        if (OWN.stream().noneMatch(a.getClass().getName()::startsWith)) {
            return;
        }
        for (var field : fields(a)) {
            if (owned(field)) {
                pair(field.get(a), field.get(b), seen);
            }
        }
    }

    private void pair(Object x, Object y, IdentityHashMap<Object, Boolean> seen) throws IllegalAccessException {
        if (x != null && x == y) {
            shared.put(x, Boolean.TRUE);
        } else {
            findShared(x, y, seen);
        }
    }

    /**
     * Changes every value held in the given fields of a state, at any depth, and nothing else: the fields a copy
     * check skips as scratch memory, so that a test can show that the state behaves the same whatever they hold.
     * Primitives and the elements of owned arrays and objects are changed; references are left alone; constants that
     * a fresh instance shares are never touched.
     *
     * @param state the state to change
     * @param fresh an instance made with the same arguments, to tell shared constants
     * @param fields the fields, as {@code Owner.field}
     * @param constants fields inside them that hold constants of the instance, never changed
     * @param <T> the type of the state
     * @return the number of values changed
     * @throws IllegalAccessException if a field cannot be read or written
     */
    public static <T> int scramble(T state, T fresh, Set<String> fields, Set<String> constants)
            throws IllegalAccessException {
        var check = new CopiedState(constants, Map.of());
        check.findShared(state, fresh, new IdentityHashMap<>());
        check.visited = new IdentityHashMap<>();
        return check.scrambleObject(state, fields, false);
    }

    private int scrambleObject(Object state, Set<String> targets, boolean all) throws IllegalAccessException {
        if (visited.put(state, Boolean.TRUE) != null) {
            return 0;
        }
        var count = 0;
        for (var field : fields(state)) {
            var hit = all || targets.contains(qualified(field));
            var value = field.get(state);
            if (owned(field)) {
                if (value != null && !shared.containsKey(value)) {
                    count += scrambleValue(value, targets, hit);
                }
            } else if (hit && field.getType().isPrimitive() && !Modifier.isFinal(field.getModifiers())) {
                field.set(state, other(field.getType(), value));
                count++;
            }
        }
        return count;
    }

    private int scrambleValue(Object value, Set<String> targets, boolean all) throws IllegalAccessException {
        if (!value.getClass().isArray()) {
            return OWN.stream().anyMatch(value.getClass().getName()::startsWith)
                    ? scrambleObject(value, targets, all) : 0;
        }
        if (visited.put(value, Boolean.TRUE) != null) {
            return 0;
        }
        var count = 0;
        var element = value.getClass().componentType();
        for (var i = 0; i < Array.getLength(value); i++) {
            var item = Array.get(value, i);
            if (element.isPrimitive()) {
                if (all) {
                    Array.set(value, i, other(element, item));
                    count++;
                }
            } else if (item != null && !shared.containsKey(item)) {
                count += scrambleValue(item, targets, all);
            }
        }
        return count;
    }

    /** {@return the fields of some value paths, as a skip list names them} */
    private Set<String> owners(List<String> paths) {
        var out = new TreeSet<String>();
        for (var path : paths) {
            var owner = owners.get(path);
            while (owner == null && path.endsWith("]")) {
                path = path.substring(0, path.lastIndexOf('['));
                owner = owners.get(path);
            }
            out.add(owner == null ? path : owner);
        }
        return out;
    }

    /** {@return the name a skip list gives a field} */
    private static String qualified(Field field) {
        var owner = field.getDeclaringClass().getName();
        return owner.substring(owner.lastIndexOf('.') + 1) + "." + field.getName();
    }

    private List<Field> fields(Object state) {
        var fields = new ArrayList<Field>();
        for (Class<?> type = state.getClass(); type != Object.class && type != null; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (skipped.contains(qualified(field))) {
                    skippedSeen.add(qualified(field));
                    continue;
                }
                field.setAccessible(true);
                fields.add(field);
            }
        }
        return fields;
    }

    /** Returns whether the elements of a field's value belong to the state. */
    private static boolean owned(Field field) {
        var type = field.getType();
        return Modifier.isFinal(field.getModifiers()) && !type.isPrimitive() && !type.isEnum() && !type.isRecord()
                && type != String.class;
    }

    private void change(Object state) throws IllegalAccessException {
        visited = new IdentityHashMap<>();
        changeObject(state);
    }

    private void changeObject(Object state) throws IllegalAccessException {
        if (visited.put(state, Boolean.TRUE) != null) {
            return;
        }
        for (var field : fields(state)) {
            var type = field.getType();
            var value = field.get(state);
            if (owned(field)) {
                if (value != null && !shared.containsKey(value)) {
                    changeInPlace(value);
                }
            } else if (Modifier.isFinal(field.getModifiers())) {
                continue;
            } else if (type.isPrimitive()) {
                field.set(state, other(type, value));
            } else if (value == null) {
                var reference = references.get(field.getName());
                if (reference == null) {
                    reference = sample(type);
                }
                // a type the test cannot make stays null, and the check reports the field as unchanged
                if (reference != null) {
                    field.set(state, reference);
                }
            } else {
                references.putIfAbsent(field.getName(), value);
                field.set(state, null);
            }
        }
    }

    /** Returns some value of a type for a field that is null: the identity is all that counts. */
    private static Object sample(Class<?> type) {
        if (type.isArray()) {
            return Array.newInstance(type.componentType(), 1);
        }
        for (var constructor : type.getDeclaredConstructors()) {
            try {
                constructor.setAccessible(true);
                return constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                        .map(parameter -> Array.get(Array.newInstance(parameter, 1), 0)).toArray());
            } catch (ReflectiveOperationException exception) {
                // it wants more than zeros
            }
        }
        return null;
    }

    private void changeInPlace(Object value) throws IllegalAccessException {
        if (!value.getClass().isArray()) {
            assertTrue(OWN.stream().anyMatch(value.getClass().getName()::startsWith),
                    () -> "the test cannot change a " + value.getClass());
            changeObject(value);
            return;
        }
        if (visited.put(value, Boolean.TRUE) != null) {
            return;
        }
        var element = value.getClass().componentType();
        for (var i = 0; i < Array.getLength(value); i++) {
            if (element.isPrimitive()) {
                Array.set(value, i, other(element, Array.get(value, i)));
            } else if (Array.get(value, i) != null && !shared.containsKey(Array.get(value, i))) {
                changeInPlace(Array.get(value, i));
            }
        }
    }

    private Object other(Class<?> type, Object value) {
        if (type == boolean.class) {
            return !(boolean) value;
        }
        var step = 1 + random.nextInt(50);
        // A large value may absorb the step: the next value up changes it then.
        if (type == double.class) {
            var d = (double) value;
            var e = Double.isFinite(d) ? d + step + 0.5 : step + 0.5;
            return e != d ? e : Math.nextUp(d);
        }
        if (type == float.class) {
            var f = (float) value;
            var g = Float.isFinite(f) ? f + step + 0.5f : step + 0.5f;
            return g != f ? g : Math.nextUp(f);
        }
        if (type == long.class) {
            return (long) value + step;
        }
        if (type == int.class) {
            return (int) value + step;
        }
        if (type == short.class) {
            return (short) ((short) value + step);
        }
        if (type == char.class) {
            return (char) ((char) value + step);
        }
        return (byte) ((byte) value + step);
    }

    /**
     * Returns the value of every field by its path: a list of the elements of an array that belongs to the state, the
     * identity of a shared reference.
     */
    private Map<String, Object> values(Object state) throws IllegalAccessException {
        var values = new LinkedHashMap<String, Object>();
        visited = new IdentityHashMap<>();
        visited.put(state, Boolean.TRUE);
        collect("", state, values);
        return values;
    }

    private void collect(String path, Object state, Map<String, Object> values) throws IllegalAccessException {
        for (var field : fields(state)) {
            var name = path + field.getName();
            owners.put(name, qualified(field));
            var value = field.get(state);
            if (owned(field)) {
                if (value != null && !shared.containsKey(value)) {
                    collectInPlace(name, value, values);
                }
            } else if (!Modifier.isFinal(field.getModifiers())) {
                var reference = value != null && !field.getType().isPrimitive();
                values.put(name, reference ? "reference " + identities.computeIfAbsent(value, _ -> identities.size())
                        : String.valueOf(value));
            }
        }
    }

    private void collectInPlace(String name, Object value, Map<String, Object> values) throws IllegalAccessException {
        if (visited.put(value, Boolean.TRUE) != null) {
            return;
        }
        if (!value.getClass().isArray()) {
            collect(name + ".", value, values);
            return;
        }
        var primitive = value.getClass().componentType().isPrimitive();
        var elements = new ArrayList<>();
        for (var i = 0; i < Array.getLength(value); i++) {
            if (primitive) {
                elements.add(Array.get(value, i));
            } else if (Array.get(value, i) != null && !shared.containsKey(Array.get(value, i))) {
                collectInPlace(name + "[" + i + "]", Array.get(value, i), values);
            }
        }
        if (primitive && !elements.isEmpty()) {
            values.put(name, elements);
        }
    }
}
