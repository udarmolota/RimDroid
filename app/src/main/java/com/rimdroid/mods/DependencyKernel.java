package com.rimdroid.mods;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The dependency kernel of a mod list: the largest part of the active mods in which every mod has
 * all its modDependencies on as well. It is the opposite way to close a list's missing dependencies
 * from installing them: instead the mods that need what is not on are switched off, and with them
 * every mod that needs those, and so on. Core and the DLC declare no dependencies, so they always
 * stay. A mod with no About.xml found keeps its place: nothing is known about what it needs.
 */
public final class DependencyKernel {

    public static final class Result {
        /** The active mods that stay, in their order. */
        public final List<String> kept = new ArrayList<>();
        /** The active mods to switch off, in their order. */
        public final List<String> dropped = new ArrayList<>();
    }

    public static Result of(List<String> active, Map<String, ModList.Mod> installed) {
        Set<String> kept = new LinkedHashSet<>(active);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Iterator<String> it = kept.iterator(); it.hasNext(); ) {
                ModList.Mod m = installed.get(it.next());
                if (m != null && !allOn(m, kept)) { it.remove(); changed = true; }
            }
        }
        Result r = new Result();
        r.kept.addAll(kept);
        for (String id : new LinkedHashSet<>(active)) if (!kept.contains(id)) r.dropped.add(id);
        return r;
    }

    private static boolean allOn(ModList.Mod m, Set<String> on) {
        for (ModList.Dependency d : m.dependencies) if (!on.contains(d.packageId)) return false;
        return true;
    }

    private DependencyKernel() {}
}
