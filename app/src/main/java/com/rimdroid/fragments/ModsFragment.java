package com.rimdroid.fragments;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.rimdroid.InstanceShortcuts;
import com.rimdroid.R;
import com.rimdroid.game.GameInstance;
import com.rimdroid.game.GameInstanceManager;
import com.rimdroid.mods.DependencyClosure;
import com.rimdroid.mods.ModList;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Mods of one instance, from the drawer (the screen idea from ValDroid, RimWorld's own rules
 * underneath: ModList). One list: "Active" in load order — the order the game loads them in — then
 * "Inactive" by name, with a search field for 50–100 mods. Each row has a switch and, for downloaded
 * mods, a delete button; a tap shows the mod's details. Active mods are dragged by their handle
 * (written when the finger lifts), and a long press offers up / down / top / bottom for long trips. "Sort" orders the active mods by their authors' rules (ModSorter) and shows what
 * changes and what is missing before anything is written. Core is always on; RimDroid's own
 * built-in mod is not listed. While the game runs the list is read-only: the game rewrites ModsConfig.xml when
 * it exits and would undo any change made here.
 */
public class ModsFragment extends Fragment {

    /** Optional: the name of the instance to show at once (otherwise the player picks one). */
    public static final String ARG_INSTANCE = "instance";

    private Spinner spInstance;
    private TextView tvRunning, tvNoConfig, tvEmpty;
    private EditText etSearch;
    private RecyclerView rv;
    private final List<GameInstance> instances = new ArrayList<>();
    private final List<Object> rows = new ArrayList<>();   // String = section header, Row = a mod
    private boolean editable;
    private View btnSort, btnEnableAll, btnDisableAll, btnCopy, btnCheckUpdates, btnShrink;
    /** The update check's answers and the ones being asked, by mod folder (mods.ModUpdates). */
    private final java.util.Map<File, com.rimdroid.mods.ModUpdates.Status> updates = new java.util.HashMap<>();
    /** When each answer was asked for: a mod installed since then has none (see refresh). */
    private final java.util.Map<File, Long> askedAt = new java.util.HashMap<>();
    private final java.util.Set<File> checking = new java.util.HashSet<>();
    /** Workshop IDs of the installed mods, read once per refresh (0 = none). */
    private final java.util.Map<File, Long> workshopIds = new java.util.HashMap<>();
    /** Dragging changes only the screen; true until the new order is written on release. */
    private boolean dragged;
    private androidx.recyclerview.widget.ItemTouchHelper dragHelper;

    /** A row: the installed mod, or null for an active entry whose mod is not installed. */
    private static final class Row {
        final String packageId;
        @Nullable final ModList.Mod mod;
        final boolean active;
        Row(String packageId, @Nullable ModList.Mod mod, boolean active) { this.packageId = packageId; this.mod = mod; this.active = active; }
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_mods, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        spInstance = v.findViewById(R.id.sp_mods_instance);
        tvRunning = v.findViewById(R.id.tv_mods_game_running);
        tvNoConfig = v.findViewById(R.id.tv_mods_no_config);
        tvEmpty = v.findViewById(R.id.tv_mods_empty);
        etSearch = v.findViewById(R.id.et_mods_search);
        rv = v.findViewById(R.id.rv_mods);
        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        rv.setAdapter(adapter);
        dragHelper = new androidx.recyclerview.widget.ItemTouchHelper(dragCallback);
        dragHelper.attachToRecyclerView(rv);

        GameInstanceManager.requireSingleton().reload();
        instances.clear();
        instances.addAll(GameInstanceManager.requireSingleton().getInstances());
        List<String> names = new ArrayList<>();
        if (instances.isEmpty()) names.add(getString(R.string.no_instances));
        // Several instances: none is picked for the player (editing the wrong one's mods is too easy);
        // a single one is picked at once.
        if (instances.size() > 1) names.add(getString(R.string.choose_instance_prompt));
        for (GameInstance gi : instances) names.add(gi.getName());
        ArrayAdapter<String> a = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, names);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spInstance.setAdapter(a);
        // Opened for one instance (the "Mods" button of an install report): that one is picked.
        String wanted = getArguments() == null ? null : getArguments().getString(ARG_INSTANCE);
        if (wanted != null && savedInstanceState == null) {
            int at = names.indexOf(wanted);
            if (at >= 0) spInstance.setSelection(at);
        }
        spInstance.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View view, int pos, long id) { refresh(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a1, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a1, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refresh(); }
        });
        v.findViewById(R.id.btn_mods_install).setOnClickListener(x ->
                Navigation.findNavController(v).navigate(R.id.action_open_install));
        btnSort = v.findViewById(R.id.btn_mods_sort);
        btnSort.setOnClickListener(x -> sort());
        // A long press orders the mods no rule places by name, as RimPy does.
        btnSort.setOnLongClickListener(x -> { sort(true); return true; });
        btnEnableAll = v.findViewById(R.id.btn_mods_enable_all);
        btnDisableAll = v.findViewById(R.id.btn_mods_disable_all);
        btnEnableAll.setOnClickListener(x -> enableAllShown());
        btnDisableAll.setOnClickListener(x -> disableAllShown());
        btnCopy = v.findViewById(R.id.btn_mods_copy);
        btnCopy.setOnClickListener(x -> chooseCopyTarget());
        btnCheckUpdates = v.findViewById(R.id.btn_mods_check_updates);
        btnCheckUpdates.setOnClickListener(x -> checkAllUpdates());
        btnShrink = v.findViewById(R.id.btn_mods_shrink);
        btnShrink.setOnClickListener(x -> findBigPictures());
    }

    // ---- oversized mod pictures (mods.BigTextures) ----

    /** Looks for them off the UI thread, then asks before any file changes. */
    private void findBigPictures() {
        GameInstance gi = current();
        if (gi == null) return;
        android.content.Context app = requireContext().getApplicationContext();
        File mods = new File(gi.getGamePath(), "Mods");
        btnShrink.setEnabled(false);
        Toast.makeText(app, R.string.mods_shrink_looking, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            List<com.rimdroid.mods.BigTextures.Item> found = com.rimdroid.mods.BigTextures.find(mods);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                if (!isAdded() || getView() == null) return;
                refresh();
                if (found.isEmpty()) { Toast.makeText(app, R.string.mods_shrink_none, Toast.LENGTH_LONG).show(); return; }
                long bytes = 0;
                for (com.rimdroid.mods.BigTextures.Item i : found) bytes += i.bytes;
                new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                        .setTitle(R.string.mods_shrink)
                        .setMessage(getString(R.string.mods_shrink_confirm, found.size(),
                                com.rimdroid.mods.BigTextures.MIN_SIDE, android.text.format.Formatter.formatShortFileSize(app, bytes)))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.mods_shrink_go, (d, w) -> shrinkPictures(found))
                        .show();
            });
        }, "rd-big-textures").start();
    }

    /** One picture at a time (an 8K one takes 256 MB while it is open); Cancel stops after the current. */
    private void shrinkPictures(List<com.rimdroid.mods.BigTextures.Item> items) {
        if (InstanceShortcuts.isGameRunning(requireContext())) {
            Toast.makeText(requireContext(), R.string.mods_game_running, Toast.LENGTH_LONG).show();
            return;
        }
        android.content.Context app = requireContext().getApplicationContext();
        View box = getLayoutInflater().inflate(R.layout.dialog_texcache_progress, null);
        TextView label = box.findViewById(R.id.tv_texcache_progress);
        android.widget.ProgressBar bar = box.findViewById(R.id.pb_texcache);
        bar.setMax(items.size());
        label.setText(getString(R.string.texcache_progress, 0, items.size()));
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.mods_shrink)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (d, w) -> stop.set(true))
                .show();
        android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            int shrunk = 0, done = 0;
            long saved = 0;
            for (com.rimdroid.mods.BigTextures.Item i : items) {
                if (stop.get()) break;
                long s = com.rimdroid.mods.BigTextures.shrink(i);
                if (s > 0) { shrunk++; saved += s; }
                int at = ++done;
                ui.post(() -> {
                    bar.setProgress(at);
                    label.setText(app.getString(R.string.texcache_progress, at, items.size()));
                });
            }
            int n = shrunk;
            long freed = saved;
            ui.post(() -> {
                if (isAdded() && dialog.isShowing()) dialog.dismiss();
                Toast.makeText(app, app.getString(R.string.mods_shrink_done, n, items.size(),
                        android.text.format.Formatter.formatShortFileSize(app, freed)), Toast.LENGTH_LONG).show();
            });
        }, "rd-shrink-textures").start();
    }

    // ---- Workshop updates (mods.ModUpdates) ---------------------------------

    /** The installed Workshop mods of the current instance (not Core / DLC, with an ID). */
    private List<ModList.Mod> workshopMods() {
        List<ModList.Mod> out = new ArrayList<>();
        for (Object o : rows) {
            if (!(o instanceof Row)) continue;
            ModList.Mod m = ((Row) o).mod;
            Long id = m != null ? workshopIds.get(m.folder) : null;
            if (m != null && !m.official && id != null && id != 0) out.add(m);
        }
        return out;
    }

    /** The listed mods with no Workshop ID: Steam cannot be asked about them. */
    private int unlinkedMods() {
        int n = 0;
        for (Object o : rows) {
            ModList.Mod m = o instanceof Row ? ((Row) o).mod : null;
            Long id = m != null ? workshopIds.get(m.folder) : null;
            if (m != null && !m.official && (id == null || id == 0)) n++;
        }
        return n;
    }

    private void checkAllUpdates() {
        List<ModList.Mod> mods = workshopMods();
        if (mods.isEmpty() && unlinkedMods() > 0) { showCheckResult(0, 0, unlinkedMods()); return; }
        if (mods.isEmpty()) { Toast.makeText(requireContext(), R.string.mods_update_none_checkable, Toast.LENGTH_SHORT).show(); return; }
        checkUpdates(mods, true);
    }

    /** Asks Steam about these mods off the UI thread; {@code summary}: then say how many have updates. */
    private void checkUpdates(List<ModList.Mod> mods, boolean summary) {
        int unlinked = summary ? unlinkedMods() : 0;
        List<File> dirs = new ArrayList<>();
        for (ModList.Mod m : mods) dirs.add(m.folder);
        checking.addAll(dirs);
        adapter.notifyDataSetChanged();
        android.content.Context app = requireContext().getApplicationContext();
        long asked = System.currentTimeMillis();
        new Thread(() -> {
            java.util.Map<File, com.rimdroid.mods.ModUpdates.Status> result = com.rimdroid.mods.ModUpdates.check(dirs);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                checking.removeAll(dirs);
                for (Map.Entry<File, com.rimdroid.mods.ModUpdates.Status> answer : result.entrySet()) {
                    if (com.rimdroid.mods.ModUpdates.installedSince(answer.getKey(), asked)) continue;
                    updates.put(answer.getKey(), answer.getValue());
                    askedAt.put(answer.getKey(), asked);
                }
                if (!isAdded()) return;
                adapter.notifyDataSetChanged();
                List<ModList.Mod> outdated = new ArrayList<>();
                int noAnswer = 0;
                for (ModList.Mod m : mods) {
                    com.rimdroid.mods.ModUpdates.Status st = result.get(m.folder);
                    if (st == com.rimdroid.mods.ModUpdates.Status.UPDATE) outdated.add(m);
                    else if (st != com.rimdroid.mods.ModUpdates.Status.CURRENT) noAnswer++;
                }
                if (summary) {
                    if (outdated.isEmpty() && noAnswer < mods.size() && noAnswer + unlinked > 0) {
                        showCheckResult(mods.size() - noAnswer, noAnswer, unlinked);
                    } else if (outdated.isEmpty()) {
                        Toast.makeText(app, noAnswer > 0 ? R.string.mods_update_failed : R.string.mods_update_all_current,
                                Toast.LENGTH_LONG).show();
                    } else {
                        offerUpdates(outdated, notChecked(noAnswer, unlinked));
                    }
                } else if (mods.size() == 1) {
                    com.rimdroid.mods.ModUpdates.Status st = result.get(mods.get(0).folder);
                    Toast.makeText(app, st == com.rimdroid.mods.ModUpdates.Status.UPDATE ? R.string.mods_update_available_one
                            : st == com.rimdroid.mods.ModUpdates.Status.CURRENT ? R.string.mods_update_current_one
                            : R.string.mods_update_failed, Toast.LENGTH_SHORT).show();
                }
            });
        }, "rd-mod-updates").start();
    }

    /** How many mods the check says nothing about, and why; "" when it covered them all. */
    private String notChecked(int noAnswer, int unlinked) {
        StringBuilder sb = new StringBuilder();
        if (noAnswer > 0) sb.append(getString(R.string.mods_update_no_answer, noAnswer)).append("\n\n");
        if (unlinked > 0) sb.append(getString(R.string.mods_update_not_checked, unlinked));
        return sb.toString().trim();
    }

    /** No updates, but not every mod could be checked: "all up to date" would be untrue. */
    private void showCheckResult(int current, int noAnswer, int unlinked) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.mods_update_current_count, current))
                .setMessage(notChecked(noAnswer, unlinked))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    /** "N mods have updates: download them?" and then the usual Workshop download into this instance. */
    private void offerUpdates(List<ModList.Mod> outdated, String unchecked) {
        StringBuilder names = new StringBuilder();
        for (ModList.Mod m : outdated) names.append("• ").append(m.name).append('\n');
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(getString(R.string.mods_update_found, outdated.size()))
                .setMessage((names + "\n" + unchecked).trim())
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mods_update_download, (d, w) -> downloadUpdates(outdated))
                .show();
    }

    private void downloadUpdates(List<ModList.Mod> mods) {
        GameInstance gi = current();
        if (gi == null) return;
        if (!editable) { Toast.makeText(requireContext(), R.string.mods_game_running, Toast.LENGTH_LONG).show(); return; }
        if (com.rimdroid.SteamDownloadState.get().isDownloading()) {
            Toast.makeText(requireContext(), R.string.workshop_download_busy, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> ids = new ArrayList<>(), names = new ArrayList<>();
        for (ModList.Mod m : mods) {
            Long id = workshopIds.get(m.folder);
            if (id == null || id == 0) continue;
            ids.add(String.valueOf(id));
            names.add(m.name);
            updates.remove(m.folder);   // asked again after the install
        }
        Bundle args = new Bundle();
        args.putString(DownloadFragment.ARG_MOD_IDS, String.join(" ", ids));
        args.putString(DownloadFragment.ARG_INSTALL_INSTANCE, gi.getName());
        args.putStringArray(DownloadFragment.ARG_INSTALL_NAMES, names.toArray(new String[0]));
        args.putStringArray(DownloadFragment.ARG_INSTALL_MANUAL, new String[0]);
        // No packages to switch on: an update keeps each mod on or off as it was.
        args.putStringArray(DownloadFragment.ARG_INSTALL_PACKAGES, new String[0]);
        View root = getView();
        if (root != null) Navigation.findNavController(root).navigate(R.id.action_download_game, args);
    }

    private final Runnable modsChanged = () -> { if (isAdded()) refresh(); };

    @Override
    public void onPause() {
        if (com.rimdroid.ContentInstaller.modsChanged == modsChanged) com.rimdroid.ContentInstaller.modsChanged = null;
        super.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh();   // mods may have been installed or downloaded in the meantime
        com.rimdroid.ContentInstaller.modsChanged = modsChanged;   // ... or while this screen is open
        // A fresher copy of the players' load-order rules for the next sort, at most once a day.
        com.rimdroid.mods.CommunityRules.refreshInBackground(requireContext().getApplicationContext());
    }

    @Nullable
    private GameInstance current() {
        int i = spInstance == null ? -1 : spInstance.getSelectedItemPosition();
        if (instances.size() > 1) i--;   // the "choose an instance" line comes first
        return (i >= 0 && i < instances.size()) ? instances.get(i) : null;
    }

    private void refresh() {
        if (rv == null) return;
        rows.clear();
        GameInstance gi = current();
        boolean running = InstanceShortcuts.isGameRunning(requireContext());
        tvRunning.setVisibility(running ? View.VISIBLE : View.GONE);
        if (gi == null) {
            tvNoConfig.setVisibility(View.GONE);
            // "No mods" only when there is no instance at all, not while one is still to be chosen.
            tvEmpty.setVisibility(instances.isEmpty() ? View.VISIBLE : View.GONE);
            editable = false;
            btnSort.setEnabled(false);
            btnEnableAll.setEnabled(false);
            btnDisableAll.setEnabled(false);
            btnCopy.setEnabled(false);
            btnShrink.setEnabled(false);
            adapter.notifyDataSetChanged();
            return;
        }
        File dir = new File(gi.getGamePath());
        // A new instance has no ModsConfig.xml until the game's first start: write the one the game
        // would, so its mods can be switched on right away.
        if (!running) ModList.ensureConfig(dir);
        List<ModList.Mod> mods = ModList.installed(dir);
        List<String> order = ModList.activeOrder(dir);
        tvNoConfig.setVisibility(order == null ? View.VISIBLE : View.GONE);
        editable = !running && order != null;
        btnSort.setEnabled(editable);
        btnEnableAll.setEnabled(editable);
        btnDisableAll.setEnabled(editable);
        btnCopy.setEnabled(!running);
        btnShrink.setEnabled(!running);
        workshopIds.clear();
        for (ModList.Mod m : mods) if (!m.official) workshopIds.put(m.folder, com.rimdroid.mods.ModUpdates.workshopId(m.folder));
        // Checked while its update was still downloading: "update" is no longer true once installed.
        updates.keySet().removeIf(f -> com.rimdroid.mods.ModUpdates.installedSince(f, askedAt.getOrDefault(f, 0L)));
        btnCheckUpdates.setEnabled(true);

        String q = etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
        Map<String, ModList.Mod> byId = ModList.byId(mods);
        Set<String> activeIds = new HashSet<>();
        List<Row> active = new ArrayList<>(), inactive = new ArrayList<>();
        if (order != null) {
            for (String id : order) {
                if (ModList.BUILTIN.equals(id) || !activeIds.add(id)) continue;
                Row r = new Row(id, byId.get(id), true);
                if (matches(r, q)) active.add(r);
            }
        }
        for (ModList.Mod m : mods) {
            if (activeIds.contains(m.packageId)) continue;
            Row r = new Row(m.packageId, m, false);
            if (matches(r, q)) inactive.add(r);
        }
        rows.add(getString(R.string.mods_active, active.size()));
        rows.addAll(active);
        rows.add(getString(R.string.mods_inactive, inactive.size()));
        rows.addAll(inactive);
        tvEmpty.setVisibility(mods.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private static boolean matches(Row r, String q) {
        if (q.isEmpty()) return true;
        if (r.packageId.contains(q)) return true;
        return r.mod != null && (r.mod.name.toLowerCase(Locale.ROOT).contains(q)
                || r.mod.author.toLowerCase(Locale.ROOT).contains(q));
    }

    private void toggle(Row r, boolean on) {
        GameInstance gi = current();
        if (gi == null) return;
        if (!ModList.setActive(new File(gi.getGamePath()), r.packageId, on))
            Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
        refresh();
    }

    // ---- enable / disable everything shown (players load 150 mods at once) ----

    /** The rows on screen now (all mods, or what the search leaves) that are active or not. */
    private List<Row> shown(boolean active) {
        List<Row> out = new ArrayList<>();
        for (Object o : rows) if (o instanceof Row && ((Row) o).active == active) out.add((Row) o);
        return out;
    }

    /** Every inactive mod shown goes to the end of the load order, as the game does with one. */
    private void enableAllShown() {
        GameInstance gi = current();
        if (gi == null || !editable) return;
        File dir = new File(gi.getGamePath());
        List<String> order = ModList.activeOrder(dir);
        if (order == null) return;
        List<Row> off = shown(false);
        if (off.isEmpty()) return;
        for (Row r : off) if (!order.contains(r.packageId)) order.add(r.packageId);
        if (!ModList.writeOrder(dir, order))
            Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
        else
            Toast.makeText(requireContext(), getString(R.string.mods_enabled_n, off.size()), Toast.LENGTH_LONG).show();
        refresh();
    }

    /** Every active mod shown is switched off, except Core and the DLC (as the game keeps them);
     *  their load order is lost, so it asks first. */
    // ---- copy the mods to another instance ----

    /** Every downloaded mod of this instance into another one; optionally its load order too. */
    private void chooseCopyTarget() {
        GameInstance from = current();
        if (from == null) return;
        List<GameInstance> targets = new ArrayList<>();
        for (GameInstance gi : instances) if (gi != from && !gi.getName().equals(from.getName())) targets.add(gi);
        if (targets.isEmpty()) {
            Toast.makeText(requireContext(), R.string.mods_copy_no_target, Toast.LENGTH_LONG).show();
            return;
        }
        // The game version next to each name: mods usually carry folders for several versions, but
        // a 1.6 mod list copied into 1.7 is worth a second look.
        String[] names = new String[targets.size()];
        for (int i = 0; i < names.length; i++) {
            String ver = ModList.gameVersion(new File(targets.get(i).getGamePath()));
            names[i] = targets.get(i).getName() + (ver.isEmpty() ? "" : "  (" + ver + ")");
        }
        final int[] picked = { 0 };
        View box = getLayoutInflater().inflate(R.layout.dialog_mods_copy, null);
        android.widget.ListView list = box.findViewById(R.id.lv_mods_copy_targets);
        list.setChoiceMode(android.widget.ListView.CHOICE_MODE_SINGLE);
        list.setAdapter(new ArrayAdapter<>(requireContext(), android.R.layout.simple_list_item_single_choice, names));
        list.setItemChecked(0, true);
        list.setOnItemClickListener((p, view, pos, id) -> picked[0] = pos);
        android.widget.CheckBox withOrder = box.findViewById(R.id.cb_mods_copy_order);
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(getString(R.string.mods_copy_title, from.getName()))
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mods_copy_next, (d, w) -> chooseModsToCopy(from, targets.get(picked[0]), withOrder.isChecked()))
                .show();
    }

    /**
     * Ticks for each mod of the source (as in Zomdroid): all ticked, except those the target already
     * has (copying them would change nothing, they stay as they are), which are marked as such.
     */
    private void chooseModsToCopy(GameInstance from, GameInstance to, boolean withOrder) {
        List<ModList.Mod> mods = com.rimdroid.mods.ModCopier.listCopyable(new File(from.getGamePath()));
        if (mods.isEmpty()) {
            Toast.makeText(requireContext(), R.string.mods_copy_nothing, Toast.LENGTH_LONG).show();
            return;
        }
        Set<String> there = com.rimdroid.mods.ModCopier.installedIds(new File(to.getGamePath()));
        String[] labels = new String[mods.size()];
        boolean[] checked = new boolean[mods.size()];
        for (int i = 0; i < labels.length; i++) {
            boolean has = there.contains(mods.get(i).packageId);
            labels[i] = has ? getString(R.string.mods_copy_already_there, mods.get(i).name) : mods.get(i).name;
            checked[i] = !has;
        }
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(getString(R.string.mods_copy_pick_title, to.getName()))
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> {
                    checked[which] = isChecked;
                    updateSelectAllButton((androidx.appcompat.app.AlertDialog) d, checked);
                })
                // Set up below: the default handler would close the dialog.
                .setNeutralButton(R.string.mods_copy_uncheck_all, null)
                .setPositiveButton(R.string.mods_copy_go, (d, w) -> {
                    List<String> picked = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) if (checked[i]) picked.add(mods.get(i).packageId);
                    // Nothing ticked is fine when only the load order is wanted.
                    if (picked.isEmpty() && !withOrder) {
                        Toast.makeText(requireContext(), R.string.mods_copy_none_picked, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    copyMods(from, to, picked, withOrder);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        // One button for both ways: "Uncheck all" while everything is ticked, "Check all" otherwise,
        // so picking 3 mods out of 100 is not 97 taps.
        updateSelectAllButton(dialog, checked);
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            boolean all = true;
            for (boolean c : checked) all &= c;
            for (int i = 0; i < checked.length; i++) {
                checked[i] = !all;
                dialog.getListView().setItemChecked(i, !all);
            }
            updateSelectAllButton(dialog, checked);
        });
    }

    private void updateSelectAllButton(androidx.appcompat.app.AlertDialog dialog, boolean[] checked) {
        android.widget.Button b = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL);
        if (b == null) return;
        boolean all = true;
        for (boolean c : checked) all &= c;
        b.setText(all ? R.string.mods_copy_uncheck_all : R.string.mods_copy_check_all);
    }

    private void copyMods(GameInstance from, GameInstance to, List<String> picked, boolean withOrder) {
        if (InstanceShortcuts.isGameRunning(requireContext())) {
            Toast.makeText(requireContext(), R.string.mods_copy_game_running, Toast.LENGTH_LONG).show();
            return;
        }
        android.content.Context app = requireContext().getApplicationContext();
        androidx.appcompat.app.AlertDialog wait = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.mods_copy_running, to.getName()))
                .setMessage("…")
                .setCancelable(false)
                .show();
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            com.rimdroid.mods.ModCopier.Result r = com.rimdroid.mods.ModCopier.copy(
                    new File(from.getGamePath()), new File(to.getGamePath()), picked, withOrder,
                    (name, i, total) -> main.post(() -> wait.setMessage(i + " / " + total + "\n" + name)));
            main.post(() -> {
                wait.dismiss();
                if (!isAdded()) {
                    Toast.makeText(app, app.getString(R.string.mods_copy_done, r.copied.size(), r.alreadyThere.size()),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                StringBuilder sb = new StringBuilder(getString(R.string.mods_copy_done, r.copied.size(), r.alreadyThere.size()));
                if (withOrder) sb.append("\n\n").append(getString(r.orderWritten ? R.string.mods_copy_order_done : R.string.mods_copy_order_failed));
                if (!r.failed.isEmpty()) {
                    sb.append("\n\n").append(getString(R.string.mods_copy_failed));
                    for (String name : r.failed) sb.append("\n• ").append(name);
                }
                new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                        .setTitle(getString(R.string.mods_copy_running, to.getName()))
                        .setMessage(sb.toString())
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            });
        }, "rd-mods-copy").start();
    }

    private void disableAllShown() {
        GameInstance gi = current();
        if (gi == null || !editable) return;
        List<String> ids = new ArrayList<>();
        for (Row r : shown(true)) if (r.mod == null || !r.mod.official) ids.add(r.packageId);
        if (ids.isEmpty()) return;
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setMessage(getString(R.string.mods_disable_all_confirm, ids.size()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mods_disable_dependents_apply, (d, w) -> {
                    File dir = new File(gi.getGamePath());
                    List<String> order = ModList.activeOrder(dir);
                    if (order == null) return;
                    order.removeAll(ids);
                    if (!ModList.writeOrder(dir, order))
                        Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .show();
    }

    // ---- load order ----

    private void sort() { sort(false); }

    /** @param alphabetical mods no rule places go by name instead of keeping their places */
    /** "   needed by: A, B, C and 2 more" under a missing or switched-off dependency. */
    private void appendNeededBy(StringBuilder sb, @Nullable List<String> who) {
        if (who == null || who.isEmpty()) return;
        int shown = Math.min(who.size(), 3);
        String names = android.text.TextUtils.join(", ", who.subList(0, shown));
        if (who.size() > shown) names = getString(R.string.mods_needed_by_more, names, who.size() - shown);
        sb.append("\n   ").append(getString(R.string.mods_needed_by, names));
    }

    private void sort(boolean alphabetical) {
        GameInstance gi = current();
        if (gi == null) return;
        File dir = new File(gi.getGamePath());
        List<String> order = ModList.activeOrder(dir);
        if (order == null) return;
        List<ModList.Mod> mods = ModList.installed(dir);
        Map<String, ModList.Mod> byId = ModList.byId(mods);
        com.rimdroid.mods.ModSorter.Result r = com.rimdroid.mods.ModSorter.sort(order, byId,
                com.rimdroid.mods.CommunityRules.load(requireContext()), alphabetical);

        StringBuilder sb = new StringBuilder();
        sb.append(r.moved == 0 ? getString(R.string.mods_sort_nochange) : getString(R.string.mods_sort_moved, r.moved));
        if (!r.missing.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.mods_sort_missing));
            for (ModList.Dependency d : r.missing)
            {
                sb.append("\n• ").append(d.displayName.isEmpty() ? d.packageId : d.displayName)
                  .append(d.workshopId.isEmpty() ? "" : "  (" + d.workshopId + ")");
                appendNeededBy(sb, r.neededBy.get(d.packageId));
            }
        }
        if (!r.inactive.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.mods_sort_inactive));
            for (ModList.Mod m : r.inactive) {
                sb.append("\n• ").append(m.name);
                appendNeededBy(sb, r.neededBy.get(m.packageId));
            }
        }
        if (!r.incompatible.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.mods_sort_incompatible));
            for (String s : r.incompatible) sb.append("\n• ").append(s);
        }
        if (!r.conflicts.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.mods_sort_conflicts));
            for (String s : r.conflicts) sb.append("\n• ").append(s);
        }
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(R.string.mods_sort_title)
                .setMessage(sb.toString());
        // Unmet dependencies have two ways out: install what is missing, or switch off what needs it.
        // The second takes the negative slot; the dialog still closes with Back or a tap outside.
        boolean unmet = editable && (!r.missing.isEmpty() || !r.inactive.isEmpty());
        if (unmet) {
            b.setNegativeButton(R.string.mods_disable_dependents, (d, w) -> disableDependents());
        }
        if (r.moved > 0) {
            if (!unmet) b.setNegativeButton(android.R.string.cancel, null);
            b.setPositiveButton(R.string.mods_sort_apply, (d, w) -> {
                 if (!ModList.writeOrder(dir, r.order))
                     Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
                 refresh();
             });
        } else {
            b.setPositiveButton(android.R.string.ok, null);
        }
        if (editable) {
            DependencyClosure.Result c = DependencyClosure.of(order, byId);
            boolean download = hasWorkshopId(c.missing);
            if (download || !c.enable.isEmpty()) {
                String instance = gi.getName();
                b.setNeutralButton(download ? R.string.mods_install_missing : R.string.mods_enable_missing,
                        (d, w) -> installMissing(instance, dir, c));
            }
        }
        b.show();
    }

    /**
     * Switch off every active mod that needs a mod which is not on, then the ones needing those, and
     * so on (the list's {@link com.rimdroid.mods.DependencyKernel}), after the player confirms the list.
     * The rest keep their order; Sort opens again to show what is left to do.
     */
    private void disableDependents() {
        GameInstance gi = current();
        if (gi == null || !editable) return;
        File dir = new File(gi.getGamePath());
        List<String> order = ModList.activeOrder(dir);
        if (order == null) return;
        Map<String, ModList.Mod> byId = ModList.byId(ModList.installed(dir));
        com.rimdroid.mods.DependencyKernel.Result k = com.rimdroid.mods.DependencyKernel.of(order, byId);
        if (k.dropped.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (String id : k.dropped) {
            ModList.Mod m = byId.get(id);
            sb.append("\n• ").append(m != null ? m.name : id);
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.mods_disable_dependents)
                .setMessage(getString(R.string.mods_disable_dependents_confirm, sb.toString()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mods_disable_dependents_apply, (d, w) -> {
                    if (!ModList.writeOrder(dir, k.kept)) {
                        Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    refresh();
                    sort();
                })
                .show();
    }

    private static boolean hasWorkshopId(List<ModList.Dependency> deps) {
        for (ModList.Dependency d : deps) if (!isDlc(d) && !d.workshopId.isEmpty()) return true;
        return false;
    }

    /** Ludeon's expansions: bought on Steam, never a Workshop download. */
    private static boolean isDlc(ModList.Dependency d) {
        return d.packageId.startsWith("ludeon.rimworld");
    }

    /**
     * Close the list's dependencies ({@link com.rimdroid.mods.DependencyClosure}): switch on the needed
     * mods that are installed but off, then download the missing ones that have a Workshop ID and install
     * them into the instance (the download screen does both, the same way as the Workshop queue) and switch
     * them on. DLCs and dependencies without an ID are listed in the final report for the player to get by
     * hand. With nothing to download, Sort opens again to put the switched-on mods in place.
     */
    private void installMissing(String instance, File dir, com.rimdroid.mods.DependencyClosure.Result closure) {
        boolean download = hasWorkshopId(closure.missing);
        if (download && com.rimdroid.SteamDownloadState.get().isDownloading()) {
            Toast.makeText(requireContext(), R.string.workshop_download_busy, Toast.LENGTH_LONG).show();
            return;
        }
        if (!closure.enable.isEmpty()) {
            List<String> order = ModList.activeOrder(dir);
            if (order == null) return;
            for (String id : closure.enable) if (!order.contains(id)) order.add(id);
            if (!ModList.writeOrder(dir, order)) {
                Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            refresh();
        }
        if (!download) { sort(); return; }
        List<ModList.Dependency> missing = closure.missing;
        List<String> ids = new ArrayList<>(), names = new ArrayList<>(), manual = new ArrayList<>(),
                packages = new ArrayList<>();
        for (ModList.Dependency d : missing) {
            String name = d.displayName.isEmpty() ? d.packageId : d.displayName;
            if (isDlc(d)) manual.add(getString(R.string.mods_install_missing_dlc, name));
            else if (d.workshopId.isEmpty()) manual.add(getString(R.string.mods_install_missing_no_id, name));
            else {
                if (!ids.contains(d.workshopId)) { ids.add(d.workshopId); names.add(name); }
                packages.add(d.packageId);
            }
        }
        Bundle args = new Bundle();
        args.putString(DownloadFragment.ARG_MOD_IDS, String.join(" ", ids));
        args.putString(DownloadFragment.ARG_INSTALL_INSTANCE, instance);
        args.putStringArray(DownloadFragment.ARG_INSTALL_NAMES, names.toArray(new String[0]));
        args.putStringArray(DownloadFragment.ARG_INSTALL_MANUAL, manual.toArray(new String[0]));
        args.putStringArray(DownloadFragment.ARG_INSTALL_PACKAGES, packages.toArray(new String[0]));
        View root = getView();
        if (root != null) Navigation.findNavController(root).navigate(R.id.action_download_game, args);
    }

    private boolean draggable(int pos) {
        if (pos < 0 || pos >= rows.size() || !(rows.get(pos) instanceof Row)) return false;
        // Only the whole list: with a search filter the rows on screen are not the whole order.
        return editable && ((Row) rows.get(pos)).active && etSearch.getText().length() == 0;
    }

    private final androidx.recyclerview.widget.ItemTouchHelper.Callback dragCallback =
            new androidx.recyclerview.widget.ItemTouchHelper.Callback() {
        @Override public boolean isLongPressDragEnabled() { return false; }   // the handle starts it
        @Override public boolean isItemViewSwipeEnabled() { return false; }

        @Override
        public int getMovementFlags(@NonNull RecyclerView r, @NonNull RecyclerView.ViewHolder h) {
            return draggable(h.getAdapterPosition())
                    ? makeMovementFlags(androidx.recyclerview.widget.ItemTouchHelper.UP | androidx.recyclerview.widget.ItemTouchHelper.DOWN, 0) : 0;
        }

        @Override
        public boolean onMove(@NonNull RecyclerView r, @NonNull RecyclerView.ViewHolder from, @NonNull RecyclerView.ViewHolder to) {
            int a = from.getAdapterPosition(), b = to.getAdapterPosition();
            if (!draggable(a) || !draggable(b)) return false;   // stays inside "Active"
            rows.add(b, rows.remove(a));
            adapter.notifyItemMoved(a, b);
            dragged = true;
            return true;
        }

        @Override public void onSwiped(@NonNull RecyclerView.ViewHolder h, int direction) {}

        @Override
        public void clearView(@NonNull RecyclerView r, @NonNull RecyclerView.ViewHolder h) {
            super.clearView(r, h);
            if (!dragged) return;
            dragged = false;
            saveDraggedOrder();
        }
    };

    /** The active rows as they now stand on screen become the load order; RimDroid's own mod (not
     *  listed) keeps its index. */
    private void saveDraggedOrder() {
        GameInstance gi = current();
        if (gi == null) return;
        File dir = new File(gi.getGamePath());
        List<String> old = ModList.activeOrder(dir);
        if (old == null) return;
        List<String> order = new ArrayList<>();
        for (Object o : rows) if (o instanceof Row && ((Row) o).active) order.add(((Row) o).packageId);
        int builtin = old.indexOf(ModList.BUILTIN);
        if (builtin >= 0) order.add(Math.min(builtin, order.size()), ModList.BUILTIN);
        if (!ModList.writeOrder(dir, order))
            Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
        rv.post(this::refresh);   // after the drop animation
    }

    /** Long press on an active mod: up / down / to the top / to the bottom of the load order. */
    private void showMoveMenu(View anchor, Row r) {
        GameInstance gi = current();
        if (gi == null || !editable || !r.active) return;
        File dir = new File(gi.getGamePath());
        android.widget.PopupMenu pm = new android.widget.PopupMenu(requireContext(), anchor);
        pm.getMenu().add(0, 1, 0, R.string.mods_move_top);
        pm.getMenu().add(0, 2, 1, R.string.mods_move_up);
        pm.getMenu().add(0, 3, 2, R.string.mods_move_down);
        pm.getMenu().add(0, 4, 3, R.string.mods_move_bottom);
        pm.setOnMenuItemClickListener(item -> {
            List<String> order = ModList.activeOrder(dir);
            if (order == null) return true;
            int i = order.indexOf(r.packageId);
            if (i < 0) return true;
            order.remove(i);
            int to;
            switch (item.getItemId()) {
                case 1: to = 0; break;
                case 2: to = Math.max(0, i - 1); break;
                case 3: to = Math.min(order.size(), i + 1); break;
                default: to = order.size(); break;
            }
            order.add(to, r.packageId);
            if (!ModList.writeOrder(dir, order))
                Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
            refresh();
            return true;
        });
        pm.show();
    }

    private void confirmDelete(ModList.Mod m) {
        GameInstance gi = current();
        if (gi == null) return;
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(getString(R.string.mod_delete_title, m.name))
                .setMessage(R.string.mod_delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mod_delete_confirm, (d, w) -> {
                    if (!ModList.delete(new File(gi.getGamePath()), m))
                        Toast.makeText(requireContext(), R.string.mods_switch_failed, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .show();
    }

    private void showDetails(Row r) {
        GameInstance gi = current();
        StringBuilder sb = new StringBuilder();
        if (r.mod == null) {
            sb.append(getString(R.string.mods_not_installed));
        } else {
            ModList.Mod m = r.mod;
            if (!m.author.isEmpty()) sb.append(getString(R.string.mods_author, m.author)).append('\n');
            sb.append(m.packageId).append('\n');
            if (!m.supportedVersions.isEmpty())
                sb.append(getString(R.string.mods_versions, String.join(", ", m.supportedVersions))).append('\n');
            String gv = gi != null ? ModList.gameVersion(new File(gi.getGamePath())) : "";
            if (!m.supports(gv)) sb.append(getString(R.string.mods_made_for_note, gv)).append('\n');
            sb.append(getString(R.string.mods_folder, m.folder.getName()));
            if (!m.description.isEmpty()) {
                String d = m.description.replaceAll("\\[/?[a-zA-Z]+[^\\]]*\\]", "").trim();
                if (d.length() > 600) d = d.substring(0, 600) + "…";
                sb.append("\n\n").append(d);
            }
        }
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(r.mod != null ? r.mod.name : r.packageId)
                .setMessage(sb.toString())
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private final RecyclerView.Adapter<RecyclerView.ViewHolder> adapter = new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        @NonNull @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_mod, parent, false);
            return new RecyclerView.ViewHolder(v) {};
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            View v = h.itemView;
            Object item = rows.get(pos);
            TextView header = v.findViewById(R.id.tv_mod_header);
            View row = v.findViewById(R.id.row_mod);
            if (item instanceof String) {
                header.setVisibility(View.VISIBLE);
                header.setText((String) item);
                row.setVisibility(View.GONE);
                return;
            }
            header.setVisibility(View.GONE);
            row.setVisibility(View.VISIBLE);
            Row r = (Row) item;
            TextView name = v.findViewById(R.id.tv_mod_name), sub = v.findViewById(R.id.tv_mod_sub);
            MaterialSwitch sw = v.findViewById(R.id.sw_mod);
            ImageButton del = v.findViewById(R.id.btn_mod_delete);
            GameInstance gi = current();
            String version = gi != null ? ModList.gameVersion(new File(gi.getGamePath())) : "";

            if (r.mod == null) {
                name.setText(r.packageId);
                sub.setText(R.string.mods_not_installed);
            } else {
                name.setText(r.mod.name);
                // The game versions the author listed (the newest two), the instance's own in green;
                // no warning for the others: most 1.6 mods run on 1.7 too, and Ludeon promised to keep
                // old mods working. Then the author.
                android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder();
                java.util.List<String> vs = r.mod.supportedVersions;
                for (int k = Math.max(0, vs.size() - 2); k < vs.size(); k++) {
                    if (s.length() > 0) s.append(", ");
                    int at = s.length();
                    s.append(vs.get(k));
                    if (vs.get(k).equals(version))
                        s.setSpan(new android.text.style.ForegroundColorSpan(0xFF4CAF50), at, s.length(), 0);
                }
                if (!r.mod.author.isEmpty()) s.append(s.length() > 0 ? " · " : "").append(r.mod.author);
                sub.setText(s);
            }
            sub.setVisibility(sub.getText().length() == 0 ? View.GONE : View.VISIBLE);

            sw.setOnCheckedChangeListener(null);
            sw.setChecked(r.active);
            sw.setEnabled(editable && (r.mod == null || r.mod.canDisable() || !r.active));
            sw.setOnCheckedChangeListener((b, on) -> toggle(r, on));

            ImageButton upd = v.findViewById(R.id.btn_mod_update);
            Long wid = r.mod != null && !r.mod.official ? workshopIds.get(r.mod.folder) : null;
            if (wid == null || wid == 0) {
                upd.setVisibility(View.GONE);
            } else {
                upd.setVisibility(View.VISIBLE);
                com.rimdroid.mods.ModUpdates.Status st = updates.get(r.mod.folder);
                boolean busy = checking.contains(r.mod.folder);
                upd.setImageTintList(st == com.rimdroid.mods.ModUpdates.Status.UPDATE
                        ? android.content.res.ColorStateList.valueOf(0xFF4CAF50) : null);   // green: an update
                upd.setAlpha(busy ? 0.3f : st == com.rimdroid.mods.ModUpdates.Status.CURRENT ? 0.45f : 1f);
                upd.setEnabled(!busy);
                ModList.Mod mod = r.mod;
                upd.setOnClickListener(x -> {
                    if (updates.get(mod.folder) == com.rimdroid.mods.ModUpdates.Status.UPDATE) {
                        offerUpdates(java.util.Collections.singletonList(mod), "");
                    } else {
                        checkUpdates(java.util.Collections.singletonList(mod), false);
                    }
                });
            }

            boolean deletable = r.mod != null && r.mod.canDelete();
            del.setVisibility(deletable ? View.VISIBLE : View.INVISIBLE);
            del.setEnabled(editable);
            del.setOnClickListener(x -> confirmDelete(r.mod));
            ImageView drag = v.findViewById(R.id.iv_mod_drag);
            boolean canDrag = draggable(pos);
            drag.setVisibility(r.active ? View.VISIBLE : View.GONE);
            drag.setAlpha(canDrag ? 1f : 0.3f);
            drag.setOnTouchListener((x, e) -> {
                if (canDrag && e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) dragHelper.startDrag(h);
                return canDrag;
            });
            row.setOnClickListener(x -> showDetails(r));
            row.setOnLongClickListener(x -> { showMoveMenu(x, r); return true; });
            row.setAlpha(r.mod == null ? 0.6f : 1f);
        }

        @Override public int getItemCount() { return rows.size(); }
    };
}
