package com.rimdroid.mods;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Load-order sort, after RimpyDroid's sorter (MIT, (c) 2026 MushussuBabylon,
 * github.com/MushussuBabylon/RimpyDroid, used with the author's permission) — the way RimPy and
 * RimSort order mods.
 *
 * The rules, strongest first: what a mod needs (modDependencies, any of a dependency's
 * alternativePackageIds) loads before it; then what its author declares in About.xml (loadBefore /
 * loadAfter, their force- and ByVersion variants); then the rules players collected for mods that do
 * not declare them ({@link CommunityRules}, RimSort's database). Each rule is taken only if it does
 * not contradict the stronger ones taken before it, so the order always exists; a skipped author or
 * dependency rule is reported (the database contradicts itself in places, so its skipped rules are not).
 *
 * Among the mods free to go next the sort prefers, in this order: Harmony, Core, the DLC in release
 * order, mods the database wants on top, libraries (mods three or more others need, or named a
 * library / framework, HugsLib), every other mod, and last the mods the database wants at the bottom
 * (performance mods such as RocketMan) with everything that has to load after them. A mod that has to
 * load before a preferred one is pulled up with it, so Harmony's rule to load before Core keeps it first.
 *
 * Mods no rule orders keep their places ({@link #sort} with alphabetical false: a list that is already
 * right comes back unchanged), or go by name as in RimPy (alphabetical true).
 */
public final class ModSorter {
    static final String[] OFFICIAL = { ModList.CORE, "ludeon.rimworld.royalty", "ludeon.rimworld.ideology",
            "ludeon.rimworld.biotech", "ludeon.rimworld.anomaly", "ludeon.rimworld.odyssey" };
    private static final String HARMONY = "brrainz.harmony";

    private static final int RANK_HARMONY = 0, RANK_CORE = 10, RANK_DLC = 20, RANK_TOP = 30,
            RANK_LIBRARY = 40, RANK_NORMAL = 50, RANK_BOTTOM = 60;
    /** Needed by this many active mods: a library. */
    private static final int LIBRARY_DEPENDENTS = 3;
    private static final Pattern LIBRARY_WORDS =
            Pattern.compile("(^|[^a-z])(lib|library|libraries|framework)([^a-z]|$)|hugslib");
    /** At most this many contradictions are listed. */
    private static final int MAX_CONFLICTS = 30;

    public static final class Result {
        public final List<String> order = new ArrayList<>();
        public int moved;
        /** Required but not installed: "Name (Workshop id)". */
        public final List<ModList.Dependency> missing = new ArrayList<>();
        /** Required, installed, but switched off: their mods. */
        public final List<ModList.Mod> inactive = new ArrayList<>();
        /** For each missing dependency (its packageId) and each inactive mod (its id): the names of
         *  the active mods that need it, in load order. */
        public final Map<String, List<String>> neededBy = new HashMap<>();
        /** "A → B": a dependency or author rule that was skipped, the opposite already being required. */
        public final List<String> conflicts = new ArrayList<>();
        /** "A ↔ B": both on, one says it is incompatible with the other. */
        public final List<String> incompatible = new ArrayList<>();
    }

    public static Result sort(List<String> current, Map<String, ModList.Mod> installed,
                              Map<String, CommunityRules.Rule> community, boolean alphabetical) {
        Result r = new Result();
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(current));
        int n = ids.size();
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < n; i++) index.put(ids.get(i), i);
        List<List<Integer>> succ = new ArrayList<>();
        for (int i = 0; i < n; i++) succ.add(new ArrayList<>());

        // ---- the rules, strongest first, each only if it keeps the order possible ----
        for (String id : ids) {
            ModList.Mod m = installed.get(id);
            if (m == null) continue;
            for (ModList.Dependency d : m.dependencies)
                for (String dep : d.allIds()) rule(dep, id, true, ids, index, succ, installed, r);
        }
        for (String id : ids) {
            ModList.Mod m = installed.get(id);
            if (m == null) continue;
            for (String a : m.loadAfter) rule(a, id, true, ids, index, succ, installed, r);
            for (String b : m.loadBefore) rule(id, b, true, ids, index, succ, installed, r);
        }
        for (String id : ids) {
            CommunityRules.Rule c = community.get(id);
            if (c == null) continue;
            for (String a : c.loadAfter) rule(a, id, false, ids, index, succ, installed, r);
            for (String b : c.loadBefore) rule(id, b, false, ids, index, succ, installed, r);
        }

        // ---- preference ranks ----
        Map<String, Integer> dependents = new HashMap<>();
        for (String id : ids) {
            ModList.Mod m = installed.get(id);
            if (m == null) continue;
            for (ModList.Dependency d : m.dependencies) {
                String hit = d.foundIn(index.keySet());
                if (hit != null) dependents.merge(hit, 1, Integer::sum);
            }
        }
        int[] rank = new int[n];
        for (int i = 0; i < n; i++) {
            String id = ids.get(i);
            Integer deps = dependents.get(id);
            rank[i] = baseRank(id, installed.get(id), community.get(id), deps == null ? 0 : deps);
        }
        // What has to load after a bottom mod cannot come before it: the bottom too.
        ArrayDeque<Integer> stack = new ArrayDeque<>();
        for (int i = 0; i < n; i++) if (rank[i] == RANK_BOTTOM) stack.push(i);
        while (!stack.isEmpty()) {
            int v = stack.pop();
            for (int w : succ.get(v)) if (rank[w] != RANK_BOTTOM) { rank[w] = RANK_BOTTOM; stack.push(w); }
        }
        // A mod that has to load before a preferred one is pulled up to its rank.
        int[] topo = plainTopo(n, succ);
        for (int k = topo.length - 1; k >= 0; k--) {
            int v = topo[k];
            for (int w : succ.get(v)) if (rank[w] < rank[v]) rank[v] = rank[w];
        }

        // ---- Kahn's algorithm: of the mods free to go next, the best rank, then the tie-break ----
        String[] name = new String[n];
        for (int i = 0; i < n; i++) {
            ModList.Mod m = installed.get(ids.get(i));
            name[i] = (m != null ? m.name : ids.get(i)).toLowerCase(Locale.ROOT) + "\u0000" + ids.get(i);
        }
        PriorityQueue<Integer> ready = new PriorityQueue<>(Math.max(n, 1), (a, b) -> {
            if (rank[a] != rank[b]) return Integer.compare(rank[a], rank[b]);
            if (alphabetical) {
                int c = name[a].compareTo(name[b]);
                if (c != 0) return c;
            }
            return Integer.compare(a, b);   // where it stood
        });
        int[] in = new int[n];
        for (int v = 0; v < n; v++) for (int w : succ.get(v)) in[w]++;
        for (int i = 0; i < n; i++) if (in[i] == 0) ready.add(i);
        while (!ready.isEmpty()) {
            int v = ready.poll();
            r.order.add(ids.get(v));
            for (int w : succ.get(v)) if (--in[w] == 0) ready.add(w);
        }
        if (r.order.size() != n) {   // cannot happen (only rules that keep it acyclic were taken)
            Set<String> placed = new HashSet<>(r.order);
            for (String id : ids) if (!placed.contains(id)) r.order.add(id);
        }
        for (int i = 0; i < n; i++) if (!r.order.get(i).equals(ids.get(i))) r.moved++;

        // ---- warnings: what the active mods need, and incompatible pairs ----
        Set<String> active = new HashSet<>(ids), seenMissing = new HashSet<>(), seenInactive = new HashSet<>();
        Set<String> seenPairs = new HashSet<>();
        for (String id : ids) {
            ModList.Mod m = installed.get(id);
            if (m == null) continue;
            for (ModList.Dependency d : m.dependencies) {
                if (d.foundIn(active) != null) continue;
                String have = d.foundIn(installed.keySet());
                String key = have == null ? d.packageId : have;
                if (have == null) { if (seenMissing.add(d.packageId)) r.missing.add(d); }
                else if (seenInactive.add(have)) r.inactive.add(installed.get(have));
                List<String> who = r.neededBy.computeIfAbsent(key, k -> new ArrayList<>());
                if (!who.contains(m.name)) who.add(m.name);
            }
            for (String other : m.incompatibleWith) incompatible(m, other, installed, active, seenPairs, r);
        }
        for (String id : ids) {
            ModList.Mod m = installed.get(id);
            CommunityRules.Rule c = community.get(id);
            if (m == null || c == null) continue;
            for (String other : c.incompatibleWith) incompatible(m, other, installed, active, seenPairs, r);
        }
        return r;
    }

    /**
     * "first loads before second", when both are in the list and second does not already have to load
     * before first; a skipped rule that is not a collected one is reported.
     */
    private static void rule(String first, String second, boolean report, List<String> ids,
                             Map<String, Integer> index, List<List<Integer>> succ,
                             Map<String, ModList.Mod> installed, Result r) {
        Integer u = index.get(first), v = index.get(second);
        if (u == null || v == null || u.equals(v) || succ.get(u).contains(v)) return;
        if (reaches(v, u, succ)) {
            if (report && r.conflicts.size() < MAX_CONFLICTS)
                r.conflicts.add(nameOf(first, installed) + " → " + nameOf(second, installed));
            return;
        }
        succ.get(u).add(v);
    }

    private static boolean reaches(int from, int to, List<List<Integer>> succ) {
        ArrayDeque<Integer> stack = new ArrayDeque<>();
        boolean[] seen = new boolean[succ.size()];
        stack.push(from);
        seen[from] = true;
        while (!stack.isEmpty()) {
            int v = stack.pop();
            if (v == to) return true;
            for (int w : succ.get(v)) if (!seen[w]) { seen[w] = true; stack.push(w); }
        }
        return false;
    }

    private static int[] plainTopo(int n, List<List<Integer>> succ) {
        int[] in = new int[n];
        for (int v = 0; v < n; v++) for (int w : succ.get(v)) in[w]++;
        int[] out = new int[n];
        int count = 0;
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < n; i++) if (in[i] == 0) queue.add(i);
        while (!queue.isEmpty()) {
            int v = queue.poll();
            out[count++] = v;
            for (int w : succ.get(v)) if (--in[w] == 0) queue.add(w);
        }
        return count == n ? out : java.util.Arrays.copyOf(out, count);
    }

    private static int baseRank(String id, ModList.Mod m, CommunityRules.Rule c, int dependents) {
        if (HARMONY.equals(id)) return RANK_HARMONY;
        if (ModList.CORE.equals(id)) return RANK_CORE;
        for (int k = 1; k < OFFICIAL.length; k++) if (OFFICIAL[k].equals(id)) return RANK_DLC + k;
        if (id.startsWith("ludeon.rimworld.") || m != null && m.official) return RANK_DLC + OFFICIAL.length;
        if (c != null && c.loadTop) return RANK_TOP;
        if (c != null && c.loadBottom) return RANK_BOTTOM;
        if (dependents >= LIBRARY_DEPENDENTS) return RANK_LIBRARY;
        String name = m != null ? m.name.toLowerCase(Locale.ROOT) : "";
        if (LIBRARY_WORDS.matcher(id + " " + name).find()) return RANK_LIBRARY;
        return RANK_NORMAL;
    }

    private static String nameOf(String id, Map<String, ModList.Mod> installed) {
        ModList.Mod m = installed.get(id);
        return m != null ? m.name : id;
    }

    /** Reports "m ↔ other" once per pair, when both are on. */
    private static void incompatible(ModList.Mod m, String other, Map<String, ModList.Mod> installed,
                                     Set<String> active, Set<String> seenPairs, Result r) {
        if (!active.contains(other)) return;
        String a = m.packageId, b = other;
        if (!seenPairs.add(a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a)) return;
        r.incompatible.add(m.name + " ↔ " + nameOf(other, installed));
    }

    private ModSorter() {}
}
