package com.rimdroid.fragments;

import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.tabs.TabLayout;
import com.rimdroid.ContentInstaller;
import com.rimdroid.R;
import com.rimdroid.game.GameInstance;
import com.rimdroid.game.GameInstanceManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Dedicated "Install mod / DLC" page: pick one or multiple .zip files from anywhere on the phone (SAF),
 * choose the target instance and the MODS/DLC tab, then Install. A persistent page (not a dialog-from-callback)
 * so the selection survives the file-picker round trip reliably. Install itself reuses {@link ContentInstaller}.
 */
public class InstallContentFragment extends Fragment {

    /**
     * Optional navigation argument: the absolute path of a file to install, so the page opens with it
     * already chosen. The GOG downloader sends an expansion it has just fetched. Which instance it
     * goes into is still the user's choice when there is more than one — see onViewCreated.
     */
    public static final String ARG_PRESELECTED_FILE = "preselected_file";

    /** Tab order is the contract the Install button reads: tab 0 = mods, tab 1 = DLC. */
    private static final int TAB_DLC = 1;

    private Spinner spInstance;
    private TabLayout tabsType;
    private TextView tvFile;
    private List<GameInstance> instances = new ArrayList<>();
    private final List<Uri> selectedZips = new ArrayList<>();
    /** True while the spinner carries the "choose an instance" prompt at index 0. */
    private boolean hasInstancePrompt;
    /** True while an install started here runs; it outlives the screen. Main thread only. */
    private static boolean installing;
    /** Brings the shown screen's Install button up to date, or null when no such screen is shown. */
    private static Runnable refreshInstall;
    private final Runnable refreshThis = this::refreshInstallButton;

    private final ActivityResultLauncher<String[]> picker =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                selectedZips.clear();
                selectedZips.addAll(uris);
                updateFileText();
            });

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_install_content, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        spInstance = v.findViewById(R.id.sp_install_instance);
        tabsType   = v.findViewById(R.id.tabs_install_type);
        tabsType.addTab(tabsType.newTab().setText(R.string.install_content_mod));
        tabsType.addTab(tabsType.newTab().setText(R.string.install_content_dlc));
        tvFile     = v.findViewById(R.id.tv_install_file);
        Button btnPick = v.findViewById(R.id.btn_install_pick);
        Button btnGo   = v.findViewById(R.id.btn_install_go);

        // Opened with the file already chosen (see ARG_PRESELECTED_FILE). The picker is ZIP-only
        // because file explorers do not reliably hand over a bare .sh; a path we produced ourselves
        // never goes through it, and ContentInstaller sniffs content rather than the extension.
        String preselected = getArguments() == null
                ? null : getArguments().getString(ARG_PRESELECTED_FILE);
        if (preselected != null && !preselected.isEmpty()) {
            java.io.File chosen = new java.io.File(preselected);
            if (chosen.isFile()) {
                selectedZips.clear();
                selectedZips.add(Uri.fromFile(chosen));
                updateFileText();
                tabsType.selectTab(tabsType.getTabAt(TAB_DLC));
            }
        }

        GameInstanceManager.requireSingleton().reload();
        instances = GameInstanceManager.requireSingleton().getInstances();
        List<String> names = new ArrayList<>();
        if (instances.isEmpty()) {
            names.add(getString(R.string.no_instances));
        } else {
            // With more than one instance, index 0 is a deliberate "choose an instance" placeholder
            // rather than a real instance: preselecting one makes it far too easy to install content
            // into the wrong instance without ever looking at this field (e.g. 1.5 content into a 1.6
            // install). Install refuses to run while the placeholder is selected.
            // With exactly one instance there is no wrong choice to make, so the prompt would be
            // nothing but an extra tap - the instance is selected outright instead.
            hasInstancePrompt = instances.size() > 1;
            if (hasInstancePrompt) names.add(getString(R.string.choose_instance_prompt));
            for (GameInstance gi : instances) names.add(gi.getName());
        }
        ArrayAdapter<String> a = new ArrayAdapter<>(requireContext(),
                android.R.layout.simple_spinner_item, names);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spInstance.setAdapter(a);

        // Mod/DLC .zip, or a zip wrapping a GOG DLC .sh installer (ContentInstaller sniffs and routes it).
        btnPick.setOnClickListener(x -> picker.launch(com.rimdroid.C.mime.GAME_ARCHIVE));

        refreshInstall = refreshThis;
        refreshInstallButton();
        btnGo.setOnClickListener(x -> {
            if (instances.isEmpty() || installing) return;
            if (selectedZips.isEmpty()) {
                Toast.makeText(requireContext(), R.string.install_content_no_file, Toast.LENGTH_SHORT).show();
                return;
            }
            // The prompt, when present, shifts every real instance one place down. Nothing chosen →
            // say so instead of silently installing into whatever happened to be first.
            int idx = spInstance.getSelectedItemPosition() - (hasInstancePrompt ? 1 : 0);
            if (idx < 0 || idx >= instances.size()) {
                Toast.makeText(requireContext(), R.string.choose_instance_first, Toast.LENGTH_LONG).show();
                return;
            }
            GameInstance inst = instances.get(idx);
            boolean intoData = tabsType.getSelectedTabPosition() == TAB_DLC;
            // A second tap used to start a second install of the same files into the same folders.
            installing = true;
            refreshInstallButton();
            ContentInstaller.install(requireActivity(), new ArrayList<>(selectedZips), inst, intoData,
                    new ContentInstaller.Extras() {
                        @Override public void beforeReport() {
                            installing = false;
                            if (refreshInstall != null) refreshInstall.run();
                        }
                    });
        });
    }

    @Override
    public void onDestroyView() {
        if (refreshInstall == refreshThis) refreshInstall = null;
        super.onDestroyView();
    }

    private void refreshInstallButton() {
        View v = getView();
        if (v == null) return;
        Button go = v.findViewById(R.id.btn_install_go);
        go.setEnabled(!installing && !instances.isEmpty());
        go.setText(installing ? R.string.installing : R.string.install_content_go);
    }

    private void updateFileText() {
        if (selectedZips.isEmpty()) {
            tvFile.setText(R.string.install_content_no_file);
        } else if (selectedZips.size() == 1) {
            tvFile.setText(displayName(selectedZips.get(0)));
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(getString(R.string.install_content_files_selected, selectedZips.size())).append("\n");
            for (Uri uri : selectedZips) {
                sb.append("• ").append(displayName(uri)).append("\n");
            }
            tvFile.setText(sb.toString().trim());
        }
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor c = requireContext().getContentResolver().query(
                uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        String seg = uri.getLastPathSegment();
        return seg != null ? seg : "selected.zip";
    }
}
