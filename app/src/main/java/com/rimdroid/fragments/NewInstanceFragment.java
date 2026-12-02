package com.rimdroid.fragments;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;

import com.rimdroid.InstallerService;
import com.rimdroid.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;

public class NewInstanceFragment extends Fragment {

    // The instance name is a directory name inside the built-in X server's Unix-socket path
    // (<home>/instances/<name>/tmp/.X11-unix/X0). Android's sun_path is only 108 bytes and our
    // native binder silently truncates an over-long path, so a long name makes the X server fail
    // to bind and the whole launch crashes with "Failed to allocate XConnectorEpoll" — the game
    // never starts (seen on a Mi 10T Pro, 2026-07-23, whose name was auto-filled from a long zip
    // filename). Cap the name well under the byte budget: the fixed prefix+suffix take ~59 bytes,
    // leaving ~48; 40 keeps a margin for work-profile/cloned-app user dirs (/data/user/<n>/...).
    private static final int MAX_NAME_LEN = 40;

    /**
     * Optional navigation argument: the absolute path of an archive to install, so the screen opens
     * with the file already chosen and the picker is never needed. Used by the GOG downloader,
     * which hands over the installer it just fetched.
     */
    public static final String ARG_PRESELECTED_FILE = "preselected_file";

    /**
     * Optional navigation argument, alongside {@link #ARG_PRESELECTED_FILE}: absolute paths of GOG
     * expansion installers to extract into the new instance after the game, so it comes up with its
     * expansions in one step. Dropped if the user picks a different archive — they belong to the
     * game that was handed over.
     */
    public static final String ARG_EXTRA_FILES = "extra_files";

    private EditText etInstanceName;
    private Button   btnPickZip;
    private Button   btnInstall;
    private TextView tvSelectedZip;

    private Uri selectedZipUri;
    /** Expansion installers riding along with the handed-over game (see ARG_EXTRA_FILES). */
    private ArrayList<String> extraInstallers = new ArrayList<>();
    private String lastInstanceName;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver installerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (InstallerService.BROADCAST_DONE.equals(action)) {
                adviseDriverThenLeave();
            } else if (InstallerService.BROADCAST_ERROR.equals(action)) {
                mainHandler.post(() -> {
                    btnInstall.setEnabled(true);
                    btnInstall.setText(R.string.install);
                    String msg = intent.getStringExtra(InstallerService.EXTRA_MESSAGE);
                    etInstanceName.setError(msg != null ? msg : getString(R.string.error_name_required));
                });
            }
        }
    };

    private final ActivityResultLauncher<String[]> zipPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                selectedZipUri = uri;
                extraInstallers = new ArrayList<>();   // they belonged to the handed-over game
                tvSelectedZip.setText(uri.getLastPathSegment());
                // Deliberately do NOT auto-fill the name from the zip filename: repack zips carry
                // very long names that blow the X-socket path budget (see MAX_NAME_LEN). The field
                // is pre-filled with a short free default in onViewCreated; the user can still edit
                // it, and startInstall enforces the length + collision checks.
                if (etInstanceName.getText().toString().trim().isEmpty()) {
                    etInstanceName.setText(freeDefaultName());
                }
                btnInstall.setEnabled(true);
            });

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_new_instance, container, false);
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        etInstanceName = view.findViewById(R.id.et_instance_name);
        btnPickZip     = view.findViewById(R.id.btn_pick_zip);
        btnInstall     = view.findViewById(R.id.btn_install);
        tvSelectedZip  = view.findViewById(R.id.tv_selected_zip);

        btnInstall.setEnabled(false);

        // Opened with the file already chosen (see ARG_PRESELECTED_FILE). The picker below is
        // deliberately ZIP-only because most file explorers will not hand over a bare GOG .sh —
        // but a path we produced ourselves never goes through the picker, so that restriction does
        // not apply here, and InstallerService sniffs content rather than the extension anyway.
        String preselected = getArguments() == null
                ? null : getArguments().getString(ARG_PRESELECTED_FILE);
        if (preselected != null && !preselected.isEmpty()) {
            File chosen = new File(preselected);
            if (chosen.isFile()) {
                selectedZipUri = Uri.fromFile(chosen);
                ArrayList<String> extras = getArguments().getStringArrayList(ARG_EXTRA_FILES);
                if (extras != null) extraInstallers = extras;
                tvSelectedZip.setText(extraInstallers.isEmpty() ? chosen.getName()
                        : getString(R.string.new_instance_with_dlc,
                                chosen.getName(), extraInstallers.size()));
                btnInstall.setEnabled(true);
            }
        }

        // Pre-fill a short, always-fits default so most users just tap Install and never hit the
        // name-length limit; the field stays editable for anyone who wants a custom name.
        if (etInstanceName.getText().toString().trim().isEmpty()) {
            etInstanceName.setText(freeDefaultName());
        }

        // A RimWorld .zip, or a zip wrapping GOG .sh installers (base + DLC) — GogInstallerExtractor
        // sniffs the content and unpacks the .sh files found inside.
        btnPickZip.setOnClickListener(v -> zipPicker.launch(com.rimdroid.C.mime.GAME_ARCHIVE));

        btnInstall.setOnClickListener(v -> startInstall());

        IntentFilter f = new IntentFilter();
        f.addAction(InstallerService.BROADCAST_DONE);
        f.addAction(InstallerService.BROADCAST_ERROR);
        requireContext().registerReceiver(installerReceiver, f, Context.RECEIVER_NOT_EXPORTED);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        requireContext().unregisterReceiver(installerReceiver);
    }

    /** On install success: detect the GPU, set the recommended driver on the new instance, show a
     *  one-time dialog, then return to the launcher. */
    private void adviseDriverThenLeave() {
        final String inst = lastInstanceName;
        if (inst == null) { leave(); return; }
        new Thread(() -> {
            final com.rimdroid.GpuDriverAdvisor.Result r =
                    com.rimdroid.GpuDriverAdvisor.applyRecommendedDriver(inst);
            mainHandler.post(() -> {
                if (!isAdded() || getView() == null) return;
                leave();   // the driver is set quietly, no notice (her call, 2026-12-02)
            });
        }, "rd-gpu-advise").start();
    }

    /** Set when an install ended while the launcher was in the background (see leave). */
    private boolean leaveOnResume;

    /**
     * Back to the launcher. Android refuses a navigation while the app is in the background (its
     * state is saved), and the screen then stayed on "Installing..." with the instance long done
     * (2026-10-18): the return waits for onResume instead.
     */
    private void leave() {
        if (!isAdded() || getView() == null) return;
        if (isStateSaved()) { leaveOnResume = true; return; }
        Navigation.findNavController(requireView()).popBackStack();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (leaveOnResume) { leaveOnResume = false; leave(); }
    }

    /** "RimWorld", or "RimWorld2"/"RimWorld3"/... — the first name with no existing instance directory. */
    private static String freeDefaultName() {
        return com.rimdroid.AppStorage.freeDefaultInstanceName();
    }

    private void startInstall() {
        if (selectedZipUri == null) return;
        String rawName = etInstanceName.getText().toString().trim();
        // Instance name = directory name = part of every game path. RimWorld 1.6 loads mod audio
        // via UnityWebRequest/curl "file://" URLs WITHOUT escaping, so a space (or other URL-hostile
        // char) in the path silently kills all mod sounds ("Curl error 3: URL rejected", found
        // 2026-07-11). Sanitize to a URL/path-safe name up front.
        final String instanceName = rawName.replaceAll("[^A-Za-z0-9._-]+", "-")
                                           .replaceAll("^-+|-+$", "");
        if (instanceName.isEmpty()) {
            etInstanceName.setError(getString(R.string.error_name_required));
            return;
        }
        // Cap the length so the X-socket path can't overflow sun_path (see MAX_NAME_LEN).
        if (instanceName.length() > MAX_NAME_LEN) {
            etInstanceName.setError(getString(R.string.error_name_too_long, MAX_NAME_LEN));
            return;
        }
        // Refuse a name whose instance directory already exists, so we never install over (or beside)
        // an existing instance. InstallerService double-checks, but catching it here gives a clear
        // field error instead of a late broadcast failure.
        if (com.rimdroid.AppStorage.requireSingleton().getInstanceDir(instanceName).exists()) {
            etInstanceName.setError(getString(R.string.error_name_exists));
            return;
        }

        lastInstanceName = instanceName;
        btnInstall.setEnabled(false);
        btnInstall.setText(R.string.installing);

        // Grab the context HERE, on the UI thread: copying the zip takes long enough for the user to
        // leave the screen, and requireContext()/requireActivity() from the worker then throw
        // IllegalStateException ("Fragment not attached") — an uncaught crash on a background thread,
        // seen in a tester's log. The application context outlives the fragment; UI touches go
        // through mainHandler behind an isAdded() check.
        final android.content.Context appCtx = requireContext().getApplicationContext();
        final String[] extras = extraInstallers.toArray(new String[0]);
        final Uri zipUri = selectedZipUri;
        final String title = getString(R.string.install_progress_installing, instanceName);
        final String copying = getString(R.string.install_progress_copying);
        InstallerService.postState(title, copying, -1);
        new Thread(() -> {
            try {
                File cacheZip = new File(appCtx.getCacheDir(), "instance.zip");
                com.rimdroid.InstallerService.busy = true;   // the launcher must not clear it while it is copied
                long size = -1;
                try (android.database.Cursor c = appCtx.getContentResolver().query(zipUri,
                        new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
                    if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
                } catch (Exception ignored) { }
                try (InputStream in = appCtx.getContentResolver().openInputStream(zipUri);
                     FileOutputStream out = new FileOutputStream(cacheZip)) {
                    byte[] buf = new byte[65536];
                    int len;
                    long copied = 0, lastPost = 0;
                    while ((len = in.read(buf)) != -1) {
                        out.write(buf, 0, len);
                        copied += len;
                        long now = android.os.SystemClock.uptimeMillis();
                        if (size > 0 && now - lastPost >= 300) {
                            lastPost = now;
                            InstallerService.postState(title, copying, (int) Math.min(100, copied * 100 / size));
                        }
                    }
                }
                InstallerService.startInstallInstance(
                        appCtx, cacheZip.getAbsolutePath(), instanceName, extras);
            } catch (Exception e) {
                com.rimdroid.InstallerService.busy = false;
                InstallerService.postIdle();
                mainHandler.post(() -> android.widget.Toast.makeText(appCtx,
                        "Install failed: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show());
            }
        }).start();
        // Back to the main screen at once: the progress shows there (as in Zomdroid), with the new
        // instance and the driver dialog when it is done.
        leave();
    }
}
