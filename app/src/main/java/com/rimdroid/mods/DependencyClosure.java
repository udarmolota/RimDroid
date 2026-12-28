package com.rimdroid.mods;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The dependency closure of a mod list: what has to be added so that every active mod has all its
 * modDependencies on (one of a dependency's alternativePackageIds counts). The installed ones are switched on, and what they need in turn is added the
 * same way; the ones not installed are left to download. The opposite way out is
 * {@link DependencyKernel}, which switches off the mods that need what is missing.
 */
public final class DependencyClosure {

    public static final class Result {
        /** Installed but switched off, needed directly or through another mod: switch them on. */
        public final List<String> enable = new ArrayList<>();
        /** Needed, directly or through a mod to switch on, but not installed. Each package once. */
        public final List<ModList.Dependency> missing = new ArrayList<>();
    }

    public static Result of(List<String> active, Map<String, ModList.Mod> installed) {
        Result r = new Result();
        Set<String> on = new LinkedHashSet<>(active), seenMissing = new HashSet<>();
        ArrayDeque<String> todo = new ArrayDeque<>(on);
        while (!todo.isEmpty()) {
            ModList.Mod m = installed.get(todo.poll());
            if (m == null) continue;
            for (ModList.Dependency d : m.dependencies) {
                if (d.foundIn(on) != null) continue;   // it or one of its alternatives is on
                String have = d.foundIn(installed.keySet());
                if (have != null) {
                    on.add(have);
                    r.enable.add(have);
                    todo.add(have);
                } else if (seenMissing.add(d.packageId)) {
                    r.missing.add(d);
                }
            }
        }
        return r;
    }

    private DependencyClosure() {}
}
