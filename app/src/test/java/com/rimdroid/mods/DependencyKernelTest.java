package com.rimdroid.mods;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class DependencyKernelTest {
    private final Map<String, ModList.Mod> installed = new HashMap<>();

    private void mod(String id, String... deps) {
        ModList.Mod m = new ModList.Mod(null, id, id, "", "", Arrays.asList(), false);
        for (String d : deps) m.dependencies.add(new ModList.Dependency(d, "", "", new java.util.ArrayList<>()));
        installed.put(id, m);
    }

    private DependencyKernel.Result kernel(String... active) {
        return DependencyKernel.of(Arrays.asList(active), installed);
    }

    private static List<String> list(String... ids) { return Arrays.asList(ids); }

    @Test public void satisfiedListStaysWhole() {
        mod("core"); mod("harmony"); mod("a", "harmony"); mod("b", "a", "core");
        DependencyKernel.Result r = kernel("harmony", "core", "a", "b");
        assertEquals(list("harmony", "core", "a", "b"), r.kept);
        assertEquals(list(), r.dropped);
    }

    @Test public void missingDependencyDropsItsDependentsTransitively() {
        mod("core"); mod("a", "notinstalled"); mod("b", "a"); mod("c", "b"); mod("d", "core");
        DependencyKernel.Result r = kernel("core", "c", "a", "d", "b");
        assertEquals(list("core", "d"), r.kept);
        assertEquals(list("c", "a", "b"), r.dropped);
    }

    @Test public void switchedOffDependencyCountsAsMissing() {
        mod("harmony"); mod("a", "harmony");
        DependencyKernel.Result r = kernel("a");
        assertEquals(list(), r.kept);
        assertEquals(list("a"), r.dropped);
    }

    @Test public void cycleWithAMissingDependencyIsDroppedWhole() {
        mod("a", "b"); mod("b", "a", "gone"); mod("c", "a"); mod("x", "y"); mod("y", "x");
        DependencyKernel.Result r = kernel("a", "b", "c", "x", "y");
        assertEquals(list("x", "y"), r.kept);
        assertEquals(list("a", "b", "c"), r.dropped);
    }

    @Test public void unknownModKeepsItsPlace() {
        mod("a", "unknown");
        DependencyKernel.Result r = kernel("unknown", "a");
        assertEquals(list("unknown", "a"), r.kept);
        assertEquals(list(), r.dropped);
    }
}
