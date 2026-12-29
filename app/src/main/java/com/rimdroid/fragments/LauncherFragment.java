package com.rimdroid.fragments;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.rimdroid.InstanceShortcuts;
import com.rimdroid.LauncherActivity;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.rimdroid.AppStorage;
import com.rimdroid.GameActivity;
import com.rimdroid.GameLauncher;
import com.rimdroid.InstallerService;
import com.rimdroid.LauncherPreferences;
import com.rimdroid.R;
import com.rimdroid.game.GameInstance;
import com.rimdroid.game.GameInstanceManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class LauncherFragment extends Fragment {

    private static final String TAG = "RimDroid/LauncherFrag";
    private static final int MAX_LOG_LINES = 500;

    private RecyclerView rvInstances;
    private View emptyCard;
    private volatile String pendingInstallName;   // ZIP instance being installed → GPU driver advisor
    private Button btnClearLog;
    private TextView tvLog;
    private ScrollView scrollLog;

    private final List<GameInstance> instances = new ArrayList<>();
    private RecyclerView.Adapter<RecyclerView.ViewHolder> instanceAdapter;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int logLineCount = 0;
    private boolean receiverRegistered = false;

    private final ActivityResultLauncher<String[]> zipPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                    uri -> { if (uri != null) onZipSelected(uri); });

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_launcher, container, false);
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        rvInstances        = view.findViewById(R.id.rv_instances);
        observeInstallProgress(view);
        emptyCard          = view.findViewById(R.id.launcher_empty_card);
        // The empty-state card (no instance yet): the wiki's quick start and the two in-app downloads,
        // which are otherwise only in the drawer.
        view.findViewById(R.id.btn_empty_quick_start).setOnClickListener(v -> Navigation.findNavController(v)
                .navigate(R.id.action_open_wiki, WikiFragment.section("quick-start")));
        view.findViewById(R.id.btn_empty_steam).setOnClickListener(v -> Navigation.findNavController(v)
                .navigate(R.id.action_download_game));
        view.findViewById(R.id.btn_empty_gog).setOnClickListener(v -> Navigation.findNavController(v)
                .navigate(R.id.action_gog_login));
        btnClearLog        = view.findViewById(R.id.btn_clear_log);
        tvLog              = view.findViewById(R.id.tv_log);
        scrollLog          = view.findViewById(R.id.scroll_log);

        rvInstances.setLayoutManager(new LinearLayoutManager(requireContext()));
        instanceAdapter = buildInstanceAdapter();
        rvInstances.setAdapter(instanceAdapter);

        // ZIP install is now ONLY in the drawer's "Add Instance" (which lets you name the instance
        // and refuses to overwrite). The launcher's name-less install button was a redundant subset.
        btnClearLog.setOnClickListener(v -> clearLog());

        // Hook up the log callback from GameLauncher
        GameLauncher.setLogCallback(line -> appendLog(line));

        if (!LauncherPreferences.requireSingleton().areDependenciesInstalled()) {
            appendLog("Installing renderer libraries...");
            InstallerService.startInstallDeps(requireContext());
        }

        maybeShowReleaseNotes();
        showRepackWarning(view);
        showNews(view);
    }

    /** Fetched once per app start; later visits to the home screen show what is cached. */
    private static boolean newsFetched;

    /**
     * RimWorld news under the instances: the cached posts at once, then fresh ones from Steam once
     * per app start (SteamNews). A tap opens the post on Steam.
     */
    private void showNews(View view) {
        android.content.Context app = requireContext().getApplicationContext();
        fillNews(view, com.rimdroid.SteamNews.cached(app));
        if (newsFetched) return;
        newsFetched = true;
        new Thread(() -> {
            List<com.rimdroid.SteamNews.Item> fresh = com.rimdroid.SteamNews.fetch(app);
            if (fresh != null) mainHandler.post(() -> { if (isAdded() && getView() != null) fillNews(getView(), fresh); });
        }, "rd-news").start();
    }

    /** A copy not signed with the release key: says so in red at the top, with a link to the original. */
    private void showRepackWarning(View view) {
        if (!com.rimdroid.ReportSummary.isRepacked(requireContext())) return;
        TextView warning = view.findViewById(R.id.tv_not_original);
        String url = getString(R.string.url_github_releases);
        warning.setText(getString(R.string.not_original_warning) + "\n" + getString(R.string.not_original_link, url));
        warning.setVisibility(View.VISIBLE);
        warning.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)));
            } catch (Exception ignored) {}   // no browser
        });
    }

    private void fillNews(View view, List<com.rimdroid.SteamNews.Item> items) {
        ViewGroup list = view.findViewById(R.id.ll_news_items);
        list.removeAllViews();
        view.findViewById(R.id.ll_news).setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        android.content.Context app = requireContext().getApplicationContext();
        int width = getResources().getDisplayMetrics().widthPixels;
        java.text.DateFormat df = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM);
        for (com.rimdroid.SteamNews.Item item : items) {
            View card = LayoutInflater.from(requireContext()).inflate(R.layout.item_news, list, false);
            ((TextView) card.findViewById(R.id.tv_news_date)).setText(df.format(new java.util.Date(item.date * 1000)));
            ((TextView) card.findViewById(R.id.tv_news_title)).setText(item.title);
            TextView snippet = card.findViewById(R.id.tv_news_snippet);
            snippet.setText(item.snippet);
            snippet.setVisibility(item.snippet.isEmpty() ? View.GONE : View.VISIBLE);
            card.setOnClickListener(v -> {
                try {
                    startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(item.link)));
                } catch (Exception ignored) {}   // no browser
            });
            android.widget.ImageView image = card.findViewById(R.id.iv_news_image);
            new Thread(() -> {
                android.graphics.Bitmap bmp = com.rimdroid.SteamNews.image(app, item.imageUrl, width);
                if (bmp != null) mainHandler.post(() -> { image.setImageBitmap(bmp); image.setVisibility(View.VISIBLE); });
            }, "rd-news-image").start();
            list.addView(card);
        }
    }

    /**
     * "What's new", shown once per installed version - after an update AND after a fresh install,
     * as in Zomdroid: a clean install is a common way to update, and treating those players as
     * newcomers would hide the notes from exactly them. The text ships in strings.xml instead of
     * being fetched, so it does not depend on the network being up at that moment.
     */
    private void maybeShowReleaseNotes() {
        LauncherPreferences lp = LauncherPreferences.requireSingleton();
        String current = com.rimdroid.BuildConfig.VERSION_NAME;
        if (current.equals(lp.getReleaseNotesShownFor())) return;
        lp.setReleaseNotesShownFor(current);

        // getText, not getString: the text carries <b>/<i> markup.
        android.text.SpannableString text = new android.text.SpannableString(getText(R.string.release_notes_body));
        android.text.util.Linkify.addLinks(text, android.text.util.Linkify.WEB_URLS);
        androidx.appcompat.app.AlertDialog dialog =
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                        .setTitle(getString(R.string.release_notes_title, current))
                        .setMessage(text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
        TextView message = dialog.findViewById(android.R.id.message);
        if (message != null) message.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
    }

    @Override
    public void onResume() {
        super.onResume();
        // Re-register the installer receiver and re-read disk state every time the
        // fragment becomes visible. This is what makes the Launch button switch to
        // enabled right after an instance finishes installing — without it, the
        // button only refreshed in onViewCreated and stayed disabled until the app
        // was restarted (no onResume = no refresh on return from other screens).
        registerInstallerReceiver();
        refreshInstances();
        settleSafeStarts();
        // A home-screen shortcut: start its instance as a tap on Play would.
        if (getActivity() instanceof LauncherActivity) {
            String name = ((LauncherActivity) getActivity()).takeLaunchRequest();
            boolean restart = ((LauncherActivity) getActivity()).takeLaunchIsRestart();
            if (name != null) {
                if (restart) restartWhenGameIsGone(name, 0);
                else if (!InstanceShortcuts.bringRunningGameToFront(requireContext())) {
                    for (GameInstance gi : instances) {
                        if (gi.getName().equals(name)) { launchInstance(gi); break; }
                    }
                }
            }
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        unregisterInstallerReceiver();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        GameLauncher.setLogCallback(null);
        unregisterInstallerReceiver();
    }

    // ---- Instances ----------------------------------------------------------

    private void refreshInstances() {
        GameInstanceManager.requireSingleton().reload();
        instances.clear();
        instances.addAll(GameInstanceManager.requireSingleton().getInstances());
        if (instanceAdapter != null) instanceAdapter.notifyDataSetChanged();
        if (getContext() != null) InstanceShortcuts.publish(getContext(), instances);
        int empty = instances.isEmpty() ? View.VISIBLE : View.GONE;
        if (emptyCard != null) emptyCard.setVisibility(empty);
    }

    /** One card per instance: name + a settings (gear) button + a Launch button. */
    private RecyclerView.Adapter<RecyclerView.ViewHolder> buildInstanceAdapter() {
        return new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                View v = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.game_instance_item, parent, false);
                return new RecyclerView.ViewHolder(v) {};
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                GameInstance gi = instances.get(position);
                View v = holder.itemView;
                TextView name = v.findViewById(R.id.instance_item_name);
                ImageButton more = v.findViewById(R.id.instance_item_more);
                ImageButton settings = v.findViewById(R.id.instance_item_settings);
                ImageButton launch = v.findViewById(R.id.instance_item_launch);

                // Flag an incomplete game copy (missing Data/Core etc.) right in the list, so the user
                // sees it before tapping Launch. Cheap (a few File.isFile checks). launchInstance()
                // still explains what's missing if they tap it.
                name.setText(gi.isComplete() ? gi.getName() : gi.getName() + "  ⚠ incomplete");
                // (renderer subtitle is commented out in the layout — keep the binding out too)
                // The game build under the name ("1.7.5021" from "1.7.5021 rev1365"), hidden if unknown.
                TextView version = v.findViewById(R.id.instance_item_version);
                String build = com.rimdroid.InstanceUpdater.versionOf(new java.io.File(gi.getGamePath()));
                int rev = build.indexOf(' ');
                if (rev > 0) build = build.substring(0, rev);
                version.setText(getString(R.string.instance_version, build));
                version.setVisibility(build.isEmpty() ? View.GONE : View.VISIBLE);

                launch.setOnClickListener(x -> launchInstance(gi));
                settings.setOnClickListener(x -> openInstanceSettings(gi));   // gear = straight to Settings
                more.setOnClickListener(x -> showInstanceMenu(more, gi));     // ⋮ = Manage storage / Delete
            }

            @Override
            public int getItemCount() { return instances.size(); }
        };
    }

    /** ⋮ button → a small menu: Manage storage / Delete instance. Settings now opens directly from
     *  the gear icon, so it's no longer in here. */
    private void showInstanceMenu(View anchor, GameInstance gi) {
        android.widget.PopupMenu pm = new android.widget.PopupMenu(requireContext(), anchor);
        pm.getMenuInflater().inflate(R.menu.menu_game_instance, pm.getMenu());
        // Updating in place is for RimWorld 1.7 only (InstanceUpdater).
        pm.getMenu().findItem(R.id.action_instance_update)
                .setVisible(com.rimdroid.InstanceUpdater.canUpdate(new File(gi.getGamePath())));
        // Delete is destructive: its title in the theme's error red, as a warning.
        android.view.MenuItem del = pm.getMenu().findItem(R.id.action_instance_delete);
        android.text.SpannableString delTitle = new android.text.SpannableString(del.getTitle());
        delTitle.setSpan(new android.text.style.ForegroundColorSpan(
                        androidx.core.content.ContextCompat.getColor(requireContext(), R.color.md_theme_error)),
                0, delTitle.length(), 0);
        del.setTitle(delTitle);
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_instance_storage)  { openInstanceStorage(gi); return true; }
            if (id == R.id.action_instance_update)   { openUpdate(gi); return true; }
            if (id == R.id.action_instance_shortcut) { InstanceShortcuts.pin(requireContext(), gi); return true; }
            if (id == R.id.action_instance_safe_start) { confirmSafeStart(gi); return true; }
            if (id == R.id.action_instance_delete)   { confirmDeleteInstance(gi); return true; }
            return false;
        });
        pm.show();
    }

    // ---- Safe start (game.SafeStart) -----------------------------------------

    /** Explains the safe start, then launches it: no mods, default settings, nothing of the player's touched. */
    private void confirmSafeStart(GameInstance gi) {
        if (InstanceShortcuts.bringRunningGameToFront(requireContext())) return;   // one game at a time
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(getString(R.string.safe_start_title, gi.getName()))
                .setMessage(R.string.safe_start_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.safe_start_go, (d, w) -> {
                    com.rimdroid.game.SafeStart.begin(new File(gi.getGamePath()));
                    startGame(gi);
                })
                .show();
    }

    /** A safe start that ended since the launcher last looked: say how it went, once. */
    private void settleSafeStarts() {
        for (GameInstance gi : instances) {
            String outcome = com.rimdroid.game.SafeStart.settle(requireContext(), new File(gi.getGamePath()));
            if (outcome == null) continue;
            boolean passed = com.rimdroid.game.SafeStart.PASSED.equals(outcome);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                    .setTitle(passed ? R.string.safe_start_passed_title : R.string.safe_start_failed_title)
                    .setMessage(passed ? R.string.safe_start_passed : R.string.safe_start_failed)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
    }

    private void openUpdate(GameInstance gi) {
        Bundle b = new Bundle();
        b.putString(UpdateInstanceFragment.ARG_INSTANCE, gi.getName());
        Navigation.findNavController(requireView()).navigate(R.id.action_update_instance, b);
    }

    private void openInstanceSettings(GameInstance gi) {
        Bundle b = new Bundle();
        b.putString(SettingsFragment.ARG_INSTANCE, gi.getName());
        Navigation.findNavController(requireView()).navigate(R.id.action_settings, b);
    }

    /** Open the system Documents UI directly at this instance's folder — the only way in now that the
     *  drawer's global "Manage storage" is gone (it duplicated this, unscoped). Falls back to the
     *  storage root if a file manager doesn't honour a folder-level view. */
    private void openInstanceStorage(GameInstance gi) {
        String docId = AppStorage.requireSingleton().getInstanceDir(gi.getName()).getAbsolutePath();
        try {
            android.net.Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                    com.rimdroid.C.STORAGE_PROVIDER_AUTHORITY, docId);
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
            i.setDataAndType(uri, "vnd.android.document/directory");
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            try {   // fallback: open the storage root (like the drawer's Manage Storage)
                android.net.Uri root = android.provider.DocumentsContract.buildRootsUri(
                        com.rimdroid.C.STORAGE_PROVIDER_AUTHORITY);
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                i.setDataAndType(root, "vnd.android.document/root");
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignore) {
                android.widget.Toast.makeText(requireContext(),
                        "No file manager to open storage", android.widget.Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void confirmDeleteInstance(GameInstance gi) {
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.delete_instance))
                .setMessage(getString(R.string.delete_instance_confirm, gi.getName()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete_instance, (d, w) -> deleteInstance(gi))
                .show();
    }

    private void deleteInstance(GameInstance gi) {
        final String name = gi.getName();
        final java.io.File dir = AppStorage.requireSingleton().getInstanceDir(name);
        appendLog("Deleting instance: " + name + "…");
        new Thread(() -> {
            java.util.List<String> failed = new java.util.ArrayList<>();
            deleteRecursive(dir, failed);
            final boolean gone = !dir.exists();
            com.rimdroid.InstanceSettings.delete(name);   // drop its per-instance settings keys
            com.rimdroid.InstanceUpdater.deleteBackup(name);   // and the backup of its previous build
            LauncherPreferences lp = LauncherPreferences.requireSingleton();
            if (name.equals(lp.getLastInstanceName())) lp.setLastInstanceName("");
            mainHandler.post(() -> {
                if (gone && failed.isEmpty()) {
                    appendLog("Deleted instance: " + name);
                } else {
                    appendLog("Deleted instance: " + name + " — WARNING: " + failed.size()
                            + " item(s) could not be removed (left in " + dir.getAbsolutePath() + ")");
                    int show = Math.min(failed.size(), 8);
                    for (int i = 0; i < show; i++) appendLog("  ! " + failed.get(i));
                    if (failed.size() > show) appendLog("  … and " + (failed.size() - show) + " more");
                }
                refreshInstances();
            });
        }, "rd-delete-instance").start();
    }

    /**
     * Recursively delete {@code f}, collecting paths that could not be removed into {@code failed}.
     * Symlinks are deleted as links (we never follow them into their target — RimWorld depots
     * contain symlinks, and following them both wastes work and could touch files outside the
     * instance). Read-only entries are force-made-writable first. We attempt EVERY entry even if
     * some fail, so one stubborn file no longer strands its whole parent subtree.
     */
    private static void deleteRecursive(java.io.File f, java.util.List<String> failed) {
        if (f == null) return;
        java.nio.file.Path p = f.toPath();
        boolean isLink = java.nio.file.Files.isSymbolicLink(p);
        if (!isLink && f.isDirectory()) {
            java.io.File[] kids = f.listFiles();
            if (kids != null) for (java.io.File k : kids) deleteRecursive(k, failed);
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            f.setWritable(true);
        } catch (Exception ignored) { /* best effort */ }
        try {
            java.nio.file.Files.deleteIfExists(p);   // removes the link itself for symlinks
        } catch (Exception e) {
            failed.add(f.getAbsolutePath() + " (" + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + ")");
        }
    }

    // ---- Launch -------------------------------------------------------------

    /** The game asked to be restarted (its own Restart button): its process is on the way out;
     *  start the instance once it is gone, polling briefly, so the new one is not fronted into
     *  the dying one. */
    private void restartWhenGameIsGone(String name, int attempt) {
        if (!isAdded()) return;
        if (InstanceShortcuts.isGameRunning(requireContext()) && attempt < 25) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> restartWhenGameIsGone(name, attempt + 1), 200);
            return;
        }
        for (GameInstance gi : instances) {
            if (gi.getName().equals(name)) { launchInstance(gi); break; }
        }
    }

    private void launchInstance(GameInstance gi) {
        if (gi == null) return;
        if (com.rimdroid.PendingModInstalls.isInstalling()) {   // the game would read half-replaced mods
            android.widget.Toast.makeText(requireContext(), R.string.mods_install_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        // A safe start that died unnoticed must not carry its defaults into this normal launch.
        com.rimdroid.game.SafeStart.settle(requireContext(), new File(gi.getGamePath()));
        // Block launching a game copy that's missing base content (Data/Core etc.) — it would just
        // reach RimWorld's ModLister and crash to a black screen, looking like an app bug. Tell the
        // user it's their files. isInstalled() stays lenient so the instance still shows in the list.
        java.util.List<String> missing = gi.missingCoreFiles();
        if (!missing.isEmpty()) {
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.incomplete_game_title)
                    .setMessage(getString(R.string.incomplete_game_msg, String.join("\n", missing)))
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.nav_wiki, (d, w) -> Navigation.findNavController(requireView())
                            .navigate(R.id.action_open_wiki, WikiFragment.section("get-game")))
                    .show();
            return;
        }
        com.rimdroid.InstanceSettings instSettings = gi.settings();
        // An instance that stayed on box64 while this APK carries the native engine: say so once.
        if (instSettings.getEngine() != com.rimdroid.InstanceSettings.ENGINE_NATIVE
                && !instSettings.isEngineNoticeShown() && com.rimdroid.game.NativeEngine.isSupported(gi)) {
            instSettings.setEngineNoticeShown();
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.engine_notice_title)
                    .setMessage(R.string.engine_notice_msg)
                    .setPositiveButton(R.string.engine_notice_switch, (d, w) -> {
                        instSettings.setEngine(com.rimdroid.InstanceSettings.ENGINE_NATIVE);
                        startGame(gi);
                    })
                    .setNegativeButton(R.string.engine_notice_keep, (d, w) -> startGame(gi))
                    .show();
            return;
        }
        startGame(gi);
    }

    /**
     * Encodes new or changed textures (TextureCache) before the native engine starts: a progress
     * dialog with Skip while it runs, nothing shown when the cache is current. Called on the launch
     * thread; returns when the cache is built or skipped (what is missing loads the old way).
     */
    private void buildTextureCache(GameInstance gi) {
        List<File> todo = com.rimdroid.game.TextureCache.stale(gi);
        boolean convert = com.rimdroid.game.TextureCache.assetsNeedConversion(gi);
        if (!com.rimdroid.game.TextureCache.assetsWanted()) com.rimdroid.game.TextureCache.clearConverted(gi);
        if (todo.isEmpty() && !convert) return;
        Log.i(TAG, "Texture cache: " + todo.size() + " texture(s) to encode" + (convert ? ", game assets to convert" : ""));
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Handler ui = new Handler(Looper.getMainLooper());
        androidx.appcompat.app.AlertDialog[] dialog = new androidx.appcompat.app.AlertDialog[1];
        TextView[] label = new TextView[1];
        android.widget.ProgressBar[] bar = new android.widget.ProgressBar[1];
        ui.post(() -> {
            if (!isAdded()) return;
            View v = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_texcache_progress, null);
            label[0] = v.findViewById(R.id.tv_texcache_progress);
            bar[0] = v.findViewById(R.id.pb_texcache);
            bar[0].setMax(todo.size());
            label[0].setText(getString(R.string.texcache_progress, 0, todo.size()));
            dialog[0] = new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.texcache_title)
                    .setMessage(R.string.texcache_message)
                    .setView(v)
                    .setCancelable(false)
                    .setNegativeButton(R.string.texcache_skip, (d, w) -> stop.set(true))
                    .show();
        });
        com.rimdroid.game.TextureCache.Progress show = (done, total) -> ui.post(() -> {
            if (label[0] != null) label[0].setText(getString(R.string.texcache_progress, done, total));
            if (bar[0] != null) { bar[0].setMax(total); bar[0].setProgress(done); }
        });
        if (!todo.isEmpty()) com.rimdroid.game.TextureCache.build(gi, todo, show, stop);
        // The game's own Core/DLC textures (resources.assets): one pass, not interruptible per
        // texture, so Skip only prevents it from starting.
        if (convert && !stop.get()) {
            ui.post(() -> { if (label[0] != null) label[0].setText(R.string.texcache_game_assets); });
            com.rimdroid.game.TextureCache.convertAssets(gi, show);
        }
        ui.post(() -> { if (dialog[0] != null && dialog[0].isShowing()) dialog[0].dismiss(); });
    }

    private void startGame(GameInstance gi) {
        // "Count play time on Steam": a Steam sign-in first (or none), then the game counts the hours.
        SteamPlaytimeLaunch.start(this, login -> launchGame(gi, login));
    }

    /** @param steam the Steam sign-in the game counts play time with, or null */
    private void launchGame(GameInstance gi, com.rimdroid.steam.SteamLogin steam) {
        LauncherPreferences.requireSingleton().setLastInstanceName(gi.getName());
        clearLog();

        // RimWorld 1.7 (Waylith on .NET, experimental): no Unity, no box64 — .NET in its own process.
        if (com.rimdroid.game.DotnetEngine.isWaylith(gi)) {
            if (!com.rimdroid.game.DotnetEngine.isAvailable(requireContext())) {
                appendLog("RimWorld 1.7 needs the .NET engine, which is not in this build of RimDroid.");
                return;
            }
            appendLog("Starting RimWorld 1.7 on .NET (experimental)...");
            android.content.Intent clr = com.rimdroid.game.DotnetEngine.launchIntent(requireContext(), gi);
            com.rimdroid.steam.SteamPlaytime.putExtras(clr, steam);
            requireContext().startActivity(clr);
            return;
        }

        // Native engine (experimental): Unity's Android player in its own process instead of box64.
        // Preparing writes the data archive (first launch: a few seconds), so off the UI thread.
        if (gi.settings().getEngine() == com.rimdroid.InstanceSettings.ENGINE_NATIVE
                && com.rimdroid.game.NativeEngine.isSupported(gi)) {
            android.content.Context app = requireContext().getApplicationContext();
            appendLog("Starting the native engine...");
            new Thread(() -> {
                try {
                    if (gi.settings().isTexCache()) buildTextureCache(gi);
                    android.content.Intent unity = com.rimdroid.game.NativeEngine.prepare(app, gi);
                    com.rimdroid.steam.SteamPlaytime.putExtras(unity, steam);
                    app.startActivity(unity);
                } catch (java.io.IOException | RuntimeException e) {
                    Log.e(TAG, "Native engine launch failed", e);
                    appendLog(app.getString(R.string.native_engine_failed, e.getMessage()));
                }
            }).start();
            return;
        }

        android.content.Intent gameIntent = new android.content.Intent(requireContext(), GameActivity.class);
        gameIntent.putExtra(GameActivity.EXTRA_INSTANCE_NAME, gi.getName());   // per-instance scale + controls
        com.rimdroid.steam.SteamPlaytime.putExtras(gameIntent, steam);
        requireContext().startActivity(gameIntent);

        new Thread(() -> {
            try {
                GameLauncher.launch(gi);
            } catch (ErrnoException e) {
                Log.e(TAG, "Launch failed", e);
                appendLog("ERROR: " + e.getMessage());
            }
        }).start();
    }

    // ---- Install from ZIP ---------------------------------------------------

    private void onZipSelected(Uri uri) {
        new Thread(() -> {
            try {
                File cacheZip = new File(requireContext().getCacheDir(), "instance.zip");
                try (InputStream in = requireContext().getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(cacheZip)) {
                    byte[] buf = new byte[65536];
                    int len;
                    while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                }
                String instanceName = guessInstanceName(uri);
                pendingInstallName = instanceName;
                mainHandler.post(() -> appendLog("Installing: " + instanceName + "..."));
                InstallerService.startInstallInstance(requireContext(),
                        cacheZip.getAbsolutePath(), instanceName);
            } catch (Exception e) {
                Log.e(TAG, "Failed to copy zip", e);
                appendLog("ERROR: " + e.getMessage());
            }
        }).start();
    }

    private String guessInstanceName(Uri uri) {
        try (android.database.Cursor c = requireContext().getContentResolver().query(
                uri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null) {
                    if (name.toLowerCase().endsWith(".zip"))
                        name = name.substring(0, name.length() - 4);
                    return name;
                }
            }
        } catch (Exception ignored) {}
        return "rimworld";
    }

    // ---- Install progress card (InstallerService.STATE) -----------------------

    private boolean installWasRunning;

    /** The card above the instances while an install or update runs; it follows the service's state
     *  for as long as this screen's view lives, so it is right again on every return. */
    private void observeInstallProgress(View view) {
        View card = view.findViewById(R.id.install_progress_card);
        TextView title = view.findViewById(R.id.install_progress_title);
        TextView message = view.findViewById(R.id.install_progress_message);
        com.google.android.material.progressindicator.LinearProgressIndicator bar =
                view.findViewById(R.id.install_progress_bar);
        InstallerService.STATE.observe(getViewLifecycleOwner(), st -> {
            if (st == null || !st.running) {
                card.setVisibility(View.GONE);
                if (installWasRunning) {   // just finished: the new instance, the driver dialog
                    installWasRunning = false;
                    refreshInstances();
                    InstallerService.takeDriverAdvice();   // the driver is set quietly, no notice (her call, 2026-12-02)
                }
                return;
            }
            installWasRunning = true;
            card.setVisibility(View.VISIBLE);
            title.setText(st.title);
            message.setText(st.message);
            message.setVisibility(st.message != null ? View.VISIBLE : View.GONE);
            if (st.percent < 0) {
                if (!bar.isIndeterminate()) {   // switching mode needs the bar hidden
                    bar.setVisibility(View.INVISIBLE);
                    bar.setIndeterminate(true);
                    bar.setVisibility(View.VISIBLE);
                }
            } else {
                if (bar.isIndeterminate()) {
                    bar.setVisibility(View.INVISIBLE);
                    bar.setIndeterminate(false);
                    bar.setVisibility(View.VISIBLE);
                }
                bar.setProgressCompat(st.percent, true);
            }
        });
    }

    // ---- Installer broadcast ------------------------------------------------

    private final BroadcastReceiver installerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String msg = intent.getStringExtra(InstallerService.EXTRA_MESSAGE);
            String action = intent.getAction();
            if (InstallerService.BROADCAST_PROGRESS.equals(action)) {
                appendLog(msg);
            } else if (InstallerService.BROADCAST_DONE.equals(action)) {
                appendLog(msg);
                refreshInstances();
                // The driver is now set by InstallerService and announced by the progress card's
                // observer (no notice any more); doing it here too showed the dialog twice.
                pendingInstallName = null;
            } else if (InstallerService.BROADCAST_ERROR.equals(action)) {
                appendLog("ERROR: " + msg);
            }
        }
    };

    private void registerInstallerReceiver() {
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(InstallerService.BROADCAST_PROGRESS);
        f.addAction(InstallerService.BROADCAST_DONE);
        f.addAction(InstallerService.BROADCAST_ERROR);
        requireContext().registerReceiver(installerReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
    }

    private void unregisterInstallerReceiver() {
        if (!receiverRegistered) return;
        try {
            requireContext().unregisterReceiver(installerReceiver);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered — safe to ignore.
        }
        receiverRegistered = false;
    }

    // ---- Log ----------------------------------------------------------------

    public void appendLog(String line) {
        if (line == null) return;
        mainHandler.post(() -> {
            // Cap the number of lines so the UI doesn't slow down
            if (logLineCount >= MAX_LOG_LINES) {
                String current = tvLog.getText().toString();
                int newline = current.indexOf('\n');
                if (newline >= 0) {
                    tvLog.setText(current.substring(newline + 1));
                    logLineCount--;
                }
            }
            tvLog.append(line + "\n");
            logLineCount++;
            setLogShown(true);
            scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void clearLog() {
        mainHandler.post(() -> {
            tvLog.setText("");
            logLineCount = 0;
            setLogShown(false);
        });
    }

    /** The log and its header take no room while there is nothing in it. */
    private void setLogShown(boolean shown) {
        View root = getView();
        if (root == null) return;
        int v = shown ? View.VISIBLE : View.GONE;
        root.findViewById(R.id.ll_log_header).setVisibility(v);
        scrollLog.setVisibility(v);
    }
}
