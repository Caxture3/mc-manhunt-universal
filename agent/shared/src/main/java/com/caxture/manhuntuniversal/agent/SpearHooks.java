package com.caxture.manhuntuniversal.agent;

import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.function.Predicate;

/** Bootstrap bridge. Only the Paper tick thread owns the three movement buckets. */
public final class SpearHooks implements Predicate<Object> {
    private static volatile Thread owner;
    private static final List<Map<Object,Object>> history = List.of(
            new IdentityHashMap<>(), new IdentityHashMap<>(), new IdentityHashMap<>());
    private static int current;
    private static final int LIMIT = 16384;

    public static void enable(boolean enabled) {
        owner = null;
        history.forEach(Map::clear);
        if (enabled) owner = Thread.currentThread();
    }

    private static boolean active() { return Thread.currentThread() == owner; }

    public static void nextTick() {
        if (active()) history.get(current = (current + 1) % history.size()).clear();
    }

    // Save the box before the first move of a tick. Stationary entities need no samples.
    public static void moving(Object entity, Object previous) {
        if (!active() || previous == null) return;
        var bucket = history.get(current);
        if (bucket.size() < LIMIT) bucket.putIfAbsent(entity,previous);
    }

    public static void forget(Object entity) {
        if (!active()) return;
        for (var bucket : history) bucket.remove(entity);
        // Teleport events precede the actual position write. Suppress that tick's old box too.
        var bucket = history.get(current);
        if (bucket.size() < LIMIT) bucket.put(entity,Boolean.FALSE);
    }

    static Object previous(Object entity) {
        for (int i = 1; i <= history.size(); i++) {
            Object box = history.get((current + i) % history.size()).get(entity);
            if (box != null && box != Boolean.FALSE) return box;
        }
        return null;
    }

    private final Predicate<Object> vanilla;
    private final Set<Object> seen;

    private SpearHooks(Predicate<Object> vanilla, Set<Object> seen) {
        this.vanilla = vanilla;
        this.seen = seen;
    }

    public static Predicate<Object> mark(Predicate<Object> predicate, boolean spear, boolean player) {
        return active() && spear && player ? new SpearHooks(predicate,null) : predicate;
    }

    @Override public boolean test(Object entity) {
        return (seen == null || (!seen.contains(entity) && previous(entity) != null)) && vanilla.test(entity);
    }

    public static Object box(Object entity, Object liveBox, Predicate<?> predicate) {
        if (predicate instanceof SpearHooks scan && scan.seen != null) {
            Object old = previous(entity);
            if (old != null) return old;
        }
        return liveBox;
    }

    // Reuse the exact block-clipped vanilla ray, collision margin, eligibility and multi-hit rules.
    // The extra eight blocks only widen candidate lookup, never the ray or the entity hitbox.
    public static Collection<?> supplement(Collection<?> live, Object level, Object attacker, Object start,
            Object end, Object bounds, Predicate<?> predicate, float margin, Object block,
            MethodHandle scan, MethodHandle inflate, MethodHandle entity) throws Throwable {
        if (!(predicate instanceof SpearHooks spear) || spear.seen != null || !active()) return live;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object hit : live) seen.add(entity.invoke(hit));
        var filter = new SpearHooks(spear.vanilla,seen);
        Object expanded = inflate.invoke(bounds,8.0);
        Collection<?> extra = scan.type().parameterCount() == 9
                ? (Collection<?>) scan.invoke(level,attacker,start,end,expanded,filter,margin,block,true)
                : (Collection<?>) scan.invoke(level,attacker,start,end,expanded,filter,margin,block,true,true);
        if (extra.isEmpty()) return live;
        var merged = new ArrayList<Object>(live);
        merged.addAll(extra);
        return merged;
    }

    public static void before(Object attacker, Object target, boolean spear, MethodHandle remember) throws Throwable {
        if (!active() || !spear) remember.invoke(attacker,target);
    }

    public static boolean after(boolean hit, Object attacker, Object target, boolean spear,
                                MethodHandle remember) throws Throwable {
        if (hit && active() && spear) remember.invoke(attacker,target);
        return hit;
    }

    // 26.3 calls causeExtraKnockback twice for a stab. Only the final call should send
    // the combined velocity and restore the server-side pre-hit velocity.
    public static boolean sync(boolean pending, boolean finalImpulse) {
        return pending && (finalImpulse || !active());
    }
}
