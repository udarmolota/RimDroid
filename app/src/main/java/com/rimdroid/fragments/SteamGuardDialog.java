package com.rimdroid.fragments;

import android.os.Handler;
import android.text.InputType;
import android.widget.EditText;

import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.rimdroid.R;

import java.util.concurrent.CompletableFuture;

/** The Steam Guard code prompt every Steam sign-in shows (download, Cloud saves, play time). */
final class SteamGuardDialog {
    private SteamGuardDialog() {}

    /** Asks on the main thread; "" when the screen is gone. */
    static CompletableFuture<String> ask(Fragment fragment, Handler main, boolean previousWrong, String email) {
        CompletableFuture<String> result = new CompletableFuture<>();
        main.post(() -> {
            if (!fragment.isAdded()) { result.complete(""); return; }
            EditText code = new EditText(fragment.requireContext());
            code.setHint(email != null ? fragment.getString(R.string.cloud_saves_code_email, email)
                    : fragment.getString(R.string.cloud_saves_code));
            code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            new MaterialAlertDialogBuilder(fragment.requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                    .setTitle(previousWrong ? R.string.cloud_saves_code_wrong : R.string.cloud_saves_code_title)
                    .setView(code)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok,
                            (d, w) -> result.complete(code.getText().toString().trim()))
                    .show();
        });
        return result;
    }
}
