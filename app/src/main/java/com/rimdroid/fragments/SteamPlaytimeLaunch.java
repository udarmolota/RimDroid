package com.rimdroid.fragments;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.rimdroid.DownloadKeepAliveService;
import com.rimdroid.R;
import com.rimdroid.SteamDownloadState;
import com.rimdroid.steam.SteamLogin;
import com.rimdroid.steam.SteamPlaytime;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * The Steam sign-in in front of a game start, when "Count play time on Steam" is on (ported from
 * Zomdroid): a remembered sign-in goes straight to the game, otherwise the login form and a waiting
 * window. Every window offers "Play without Steam", and a failed sign-in does too: the game always
 * starts if the player wants it to. The game's process then counts the time ({@link SteamPlaytime}).
 */
final class SteamPlaytimeLaunch {
    private final Fragment fragment;
    private final Context app;
    private final Consumer<SteamLogin> launch;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean launched;

    private SteamPlaytimeLaunch(Fragment fragment, Consumer<SteamLogin> launch) {
        this.fragment = fragment;
        this.app = fragment.requireContext().getApplicationContext();
        this.launch = launch;
    }

    /**
     * Runs {@code launch} right away when play time is off (with null) or a sign-in is remembered
     * (with it), otherwise after the sign-in windows (with the new sign-in, or null to play without).
     */
    static void start(Fragment fragment, Consumer<SteamLogin> launch) {
        Context app = fragment.requireContext().getApplicationContext();
        if (!SteamPlaytime.isEnabled(app)) {
            launch.accept(null);
            return;
        }
        SteamLogin saved = SteamLogin.saved(app);
        if (saved != null) {
            launch.accept(saved);
            return;
        }
        new SteamPlaytimeLaunch(fragment, launch).askLogin();
    }

    private void launchOnce(SteamLogin login) {
        if (launched || !fragment.isAdded()) return;
        launched = true;
        launch.accept(login);
    }

    private void playWithoutSteam() {
        SteamPlaytime.stop();
        launchOnce(null);
    }

    /** Steam login and password, or play without signing in. */
    private void askLogin() {
        Context ctx = fragment.requireContext();
        int pad = (int) (20 * ctx.getResources().getDisplayMetrics().density);
        LinearLayout form = new LinearLayout(ctx);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(pad, pad / 2, pad, 0);
        form.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        EditText etUser = new EditText(ctx);
        etUser.setHint(R.string.download_user_hint);
        etUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etUser.setSaveEnabled(false);
        EditText etPass = new EditText(ctx);
        etPass.setHint(R.string.download_pass_hint);
        etPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etPass.setSaveEnabled(false);
        CheckBox cbRemember = new CheckBox(ctx);
        cbRemember.setText(R.string.steam_session_remember);
        form.addView(etUser);
        form.addView(etPass);
        form.addView(cbRemember);
        AlertDialog dialog = new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(R.string.steam_playtime_signin_title)
                .setView(form)
                .setPositiveButton(R.string.steam_account_sign_in, null)
                .setNeutralButton(R.string.steam_playtime_play_without, (d, w) -> playWithoutSteam())
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(x -> {
            String user = etUser.getText().toString().trim();
            String pass = etPass.getText().toString();
            if (user.isEmpty()) { etUser.setError(app.getString(R.string.steam_required)); return; }
            if (pass.isEmpty()) { etPass.setError(app.getString(R.string.steam_required)); return; }
            dialog.dismiss();
            signIn(SteamLogin.credentials(app, user, pass, cbRemember.isChecked()));
        }));
        dialog.show();
    }

    /** Signs in behind a waiting window, then starts the game with the sign-in. */
    private void signIn(SteamLogin login) {
        Context ctx = fragment.requireContext();
        AlertDialog waiting = new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_RimDroid_ButtonDialog)
                .setTitle(R.string.steam_playtime_signin_title)
                .setMessage(R.string.steam_playtime_step_connect)
                .setCancelable(false)
                .setNeutralButton(R.string.steam_playtime_play_without, (d, w) -> {
                    keepAlive(false);
                    playWithoutSteam();
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> {
                    keepAlive(false);
                    SteamPlaytime.stop();
                })
                .create();
        waiting.show();
        // The player may leave for Steam Mobile to approve: keep our process alive meanwhile.
        keepAlive(true);
        SteamPlaytime.signIn(login, new SteamPlaytime.Listener() {
            @Override
            public CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email) {
                return SteamGuardDialog.ask(fragment, main, previousWrong, email);
            }

            @Override
            public void onProgress(boolean approve) {
                main.post(() -> {
                    if (waiting.isShowing()) waiting.setMessage(app.getString(approve
                            ? R.string.steam_playtime_step_approve : R.string.steam_playtime_step_connect));
                });
            }

            @Override
            public void onReady(SteamLogin ready) {
                main.post(() -> {
                    keepAlive(false);
                    if (!waiting.isShowing()) return;   // the player already chose in the window
                    waiting.dismiss();
                    launchOnce(ready);
                });
            }

            @Override
            public void onFailed(String message) {
                main.post(() -> {
                    keepAlive(false);
                    if (!waiting.isShowing()) return;
                    waiting.dismiss();
                    if (!fragment.isAdded()) return;
                    new MaterialAlertDialogBuilder(fragment.requireContext(), R.style.ThemeOverlay_RimDroid_ButtonDialog)
                            .setMessage(app.getString(R.string.steam_playtime_failed, message))
                            .setPositiveButton(R.string.steam_playtime_play_without, (d, w) -> playWithoutSteam())
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                });
            }
        });
    }

    /** Not while a download owns the same keep-alive service. */
    private void keepAlive(boolean on) {
        if (SteamDownloadState.get().isDownloading()) return;
        try {
            if (on) DownloadKeepAliveService.start(app, app.getString(R.string.steam_playtime_keepalive));
            else DownloadKeepAliveService.stop(app);
        } catch (Throwable ignored) {}
    }
}
