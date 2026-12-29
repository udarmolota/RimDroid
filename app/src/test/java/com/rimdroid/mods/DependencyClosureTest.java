package com.rimdroid.mods;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class DependencyClosureTest {
    private final Map<String, ModList.Mod> installed = new HashMap<>();

    private void mod(String id, String... deps) {
        ModList.Mod m = new ModList.Mod(null, id, id, "", "", Arrays.asList(), false);
        for (String d : deps) m.dependencies.add(new ModList.Dependency(d, "", "", new java.util.ArrayList<>()));
        installed.put(id, m);
    }

    private DependencyClosure.Result closure(String... active) {
        return DependencyClosure.of(Arrays.asList(active), installed);
    }

    private static List<String> list(String... ids) { return Arrays.asList(ids); }

    private static List<String> ids(List<ModList.Dependency> deps) {
        List<String> out = new ArrayList<>();
        for (ModList.Dependency d : deps) out.add(d.packageId);
        return out;
    }

    @Test public void satisfiedListNeedsNothing() {
        mod("harmony"); mod("a", "harmony");
        DependencyClosure.Result r = closure("harmony", "a");
        assertEquals(list(), r.enable);
        assertEquals(list(), ids(r.missing));
    }

    @Test public void switchedOffDependenciesAreSwitchedOnTransitively() {
        mod("harmony"); mod("lib", "harmony"); mod("a", "lib");
        DependencyClosure.Result r = closure("a");
        assertEquals(list("lib", "harmony"), r.enable);
        assertEquals(list(), ids(r.missing));
    }

    @Test public void dependencyOfASwitchedOnModMayBeMissing() {
        mod("lib", "gone"); mod("a", "lib", "gone"); mod("b", "absent");
        DependencyClosure.Result r = closure("a", "b");
        assertEquals(list("lib"), r.enable);
        assertEquals(list("gone", "absent"), ids(r.missing));
    }
}
