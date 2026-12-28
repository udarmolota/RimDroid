package com.rimdroid.steam;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.concurrent.CompletableFuture;

import in.dragonbra.javasteam.base.ClientMsgProtobuf;
import in.dragonbra.javasteam.enums.EMsg;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver.CMsgClientGamesPlayed;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;

/**
 * Steam play time (ported from Zomdroid, which took it from ValDroid): while the game runs, a Steam
 * session stays up marked as playing RimWorld, and Steam counts the hours. Opt-in.
 *
 * The game runs in the launcher's process only on box64; the native engine (":unity") and RimWorld
 * 1.7 (":clr") have their own, and Android may end the launcher's process while they run. So the
 * session lives in the game's process: the launcher only makes sure there is a sign-in to hand over
 * ({@link #signIn}: the password sign-in, when no sign-in is remembered) and puts it into the game's
 * intent ({@link #putExtras}); the game starts the session ({@link #startInGame}) and ends it with its
 * process ({@link #stop}). A failure here never touches the game.
 */
public final class SteamPlaytime {
    private static final String TAG = "RimDroid/SteamPlaytime";
    private static final String PREFS = "steam_account";
    private static final String KEY_ENABLED = "playtime";
    private static final int RIMWORLD = 294100;
    /** A dropped connection is retried this often, for as long as the game runs. */
    private static final long RECONNECT_MS = 30_000L;
    /** The longest wait for Steam's account data before the session is marked as playing. */
    private static final long SETTLE_MS = 5000L;

    private static final String EXTRA_ON = "rimdroid.steam.playtime";
    private static final String EXTRA_ACCOUNT = "rimdroid.steam.account";
    private static final String EXTRA_TOKEN = "rimdroid.steam.token";

    /** The sign-in before a launch, for the waiting window. Called on a worker thread. */
    public interface Listener extends SteamLogin.Guard {
        /** approve = waiting for the player in Steam Mobile; otherwise connecting. */
        void onProgress(boolean approve);
        /** Signed in: start the game with this sign-in. */
        void onReady(SteamLogin login);
        /** Not signed in; nothing is left running. */
        void onFailed(String message);
    }

    private static Session current;

    private SteamPlaytime() {}

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Launcher, before a launch: signs in (and, with "Remember", saves the sign-in), then hands it to
     * {@link Listener#onReady} and hangs up - the game's process signs in again with it.
     */
    public static synchronized void signIn(SteamLogin login, Listener listener) {
        stop();
        current = new Session(login, listener, false);
        start(current);
    }

    /** Launcher: what the game's process needs to count play time with this sign-in. */
    public static void putExtras(Intent intent, SteamLogin login) {
        if (login == null || !login.hasToken()) return;
        intent.putExtra(EXTRA_ON, true);
        // A remembered sign-in is read from its file by the game's process; any other goes along.
        if (!login.isRemembered()) {
            intent.putExtra(EXTRA_ACCOUNT, login.tokenAccount());
            intent.putExtra(EXTRA_TOKEN, login.tokenValue());
        }
    }

    /** The game's process, once the game starts: counts play time when the launcher asked for it. */
    public static synchronized void startInGame(Context context, Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_ON, false)) return;
        String account = intent.getStringExtra(EXTRA_ACCOUNT), token = intent.getStringExtra(EXTRA_TOKEN);
        SteamLogin login;
        if (account != null && token != null) {
            login = SteamLogin.handedOver(context, account, token);
        } else {
            SteamLogin.reload();
            login = SteamLogin.saved(context);
        }
        if (login == null) {
            Log.i(TAG, "play time asked for, but no Steam sign-in is kept");
            return;
        }
        stop();
        current = new Session(login, null, true);
        start(current);
    }

    private static void start(Session session) {
        Thread thread = new Thread(session, "rd-steam-playtime");
        thread.setDaemon(true);
        thread.start();
    }

    /** Game end, or "play without Steam" while signing in. */
    public static synchronized void stop() {
        Session session = current;
        current = null;
        if (session != null) session.stop();
    }

    private static final class Session implements Runnable {
        private final SteamLogin login;
        private final boolean inGame;
        private volatile Listener listener;   // null once it has been answered
        private SteamClient client;
        private SteamUser user;
        private volatile boolean running = true;
        private volatile boolean loggedOn;
        private volatile boolean playing;
        private volatile boolean accountInfo;   // Steam sent the account data after the logon
        private volatile long loggedOnAt;
        private long playingAt, nextRecordAt;   // the session's own thread only
        private final long startedAt = System.currentTimeMillis();

        Session(SteamLogin login, Listener listener, boolean inGame) {
            this.login = login;
            this.listener = listener;
            this.inGame = inGame;
        }

        void stop() {
            running = false;
            listener = null;
            // Off the caller's (main) thread: the "not playing" message and the log-off are network I/O.
            Thread end = new Thread(() -> {
                try {
                    if (playing && client != null) sendPlaying(false);
                    if (loggedOn && user != null) user.logOff();
                } catch (Throwable ignored) {}
                if (inGame) Log.i(TAG, "session ended after "
                        + ((System.currentTimeMillis() - startedAt) / 60000) + " min");
            }, "rd-steam-playtime-end");
            end.setDaemon(true);
            end.start();
        }

        @Override
        public void run() {
            try {
                client = new SteamClient();
                CallbackManager manager = new CallbackManager(client);
                user = client.getHandler(SteamUser.class);
                manager.subscribe(ConnectedCallback.class, cb -> onConnected());
                manager.subscribe(DisconnectedCallback.class, cb -> onDisconnected());
                manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);
                manager.subscribe(in.dragonbra.javasteam.steam.handlers.steamuser.callback.AccountInfoCallback.class,
                        cb -> accountInfo = true);
                // What Steam itself says about the session: which app it counts as running, and
                // why it ended the session if it did. The only proof that the mark was taken.
                manager.subscribe(in.dragonbra.javasteam.steam.handlers.steamuser.callback.PlayingSessionStateCallback.class,
                        cb -> Log.i(TAG, "Steam: playing app " + cb.getPlayingAppID()
                                + ", blocked " + cb.isPlayingBlocked()));
                manager.subscribe(in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback.class,
                        cb -> Log.i(TAG, "Steam logged the session off: " + cb.getResult()));
                Listener l = listener;
                if (l != null) l.onProgress(false);
                client.connect();
                while (running) {
                    manager.runWaitCallbacks(1000L);
                    // Not right after the logon: Steam took no notice of a mark sent 0.4 s after it
                    // (Zomdroid, 2026-12-11). Wait for the account data Steam sends next, or five seconds.
                    if (inGame && loggedOn && !playing && (accountInfo
                            || System.currentTimeMillis() - loggedOnAt > SETTLE_MS)) {
                        markPlaying();
                        playingAt = System.currentTimeMillis();
                        nextRecordAt = playingAt + 90_000L;
                    }
                    if (playing && nextRecordAt != 0 && System.currentTimeMillis() >= nextRecordAt) {
                        logRecord(((System.currentTimeMillis() - playingAt) / 1000) + " s into the game");
                        nextRecordAt = 0;   // once is enough: it shows whether the minutes move
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "session crashed: " + t.getClass().getSimpleName());
                fail(t.getClass().getSimpleName());
            } finally {
                try { if (client != null) client.disconnect(); } catch (Throwable ignored) {}
            }
        }

        private void onConnected() {
            try {
                // A remembered or handed-over sign-in logs on straight away; otherwise the password
                // sign-in, approved in Steam Mobile (the Steam Guard code as a fallback).
                login.authenticate(client, (wrong, email) -> {
                    Listener l = listener;
                    return l != null ? l.requestSteamGuardCode(wrong, email)
                            : CompletableFuture.completedFuture("");
                }, () -> {
                    Listener l = listener;
                    if (l != null) l.onProgress(true);
                });
                // Apart from the downloader's 149 and the Cloud's 151.
                if (running) user.logOn(login.logOnDetails(inGame ? 155 : 153));
            } catch (Throwable t) {
                fail(SteamLogin.authError(t));
                running = false;
            }
        }

        private void onDisconnected() {
            loggedOn = false;
            playing = false;
            accountInfo = false;
            if (!running) return;
            if (!inGame) {   // signing in before the launch: nothing to resume, do not keep the window waiting
                fail("connection lost");
                running = false;
                return;
            }
            Log.i(TAG, "connection lost, next try in " + (RECONNECT_MS / 1000) + " s");
            long until = System.currentTimeMillis() + RECONNECT_MS;
            try {
                while (running && System.currentTimeMillis() < until) Thread.sleep(500L);
            } catch (InterruptedException e) {
                return;
            }
            if (running) client.connect();
        }

        private void onLoggedOn(LoggedOnCallback cb) {
            if (cb.getResult() != EResult.OK) {
                // A sign-in Steam no longer takes is forgotten (SteamLogin.logonRejected).
                String message = login.logonRejected(cb.getResult());
                Log.w(TAG, "logon refused: " + cb.getResult());
                if (listener != null || SteamLogin.requiresNewLogin(cb.getResult())) {
                    fail(message);
                    running = false;
                }
                return;
            }
            if (!running) return;
            loggedOnAt = System.currentTimeMillis();
            loggedOn = true;
            String saved = login.logonSucceeded();   // "Remember": saved, or why not
            if (saved != null) Log.i(TAG, saved);
            if (inGame) {
                logRecord("at the logon");
                return;
            }
            // The launcher's sign-in has done its job: hand it over and hang up.
            Listener l = listener;
            listener = null;
            running = false;
            try { user.logOff(); } catch (Throwable ignored) {}
            loggedOn = false;
            if (l != null) l.onReady(login);
        }

        private void markPlaying() {
            try {
                // The session stays offline to friends on purpose: only the hours are wanted, not
                // an "online" status (as in Zomdroid).
                sendPlaying(true);
                playing = true;
                Log.i(TAG, "playing RimWorld, " + (System.currentTimeMillis() - loggedOnAt) + " ms after the logon"
                        + (accountInfo ? "" : " (no account data yet)"));
            } catch (Throwable t) {
                Log.w(TAG, "could not mark as playing: " + t.getClass().getSimpleName());
            }
        }

        /**
         * What Steam has on record for the game, straight from Steam (the request its own client
         * fills the library with): the one proof that the time is counted. Read-only. On its own
         * thread, so a slow answer never holds the session.
         */
        private void logRecord(String when) {
            Thread t = new Thread(() -> {
                try {
                    in.dragonbra.javasteam.rpc.service.Player player = client.getHandler(
                            in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages.class)
                            .createService(in.dragonbra.javasteam.rpc.service.Player.class);
                    in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient
                            .CPlayer_GetLastPlayedTimes_Response.Builder body = player.clientGetLastPlayedTimes(
                            in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient
                                    .CPlayer_GetLastPlayedTimes_Request.newBuilder().setMinLastPlayed(0).build())
                            .toFuture().get(20, java.util.concurrent.TimeUnit.SECONDS).getBody();
                    for (in.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient
                            .CPlayer_GetLastPlayedTimes_Response.Game g : body.getGamesList()) {
                        if (g.getAppid() != RIMWORLD) continue;
                        Log.i(TAG, "Steam record " + when + ": last played "
                                + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
                                        .format(new java.util.Date(g.getLastPlaytime() * 1000L))
                                + ", total " + g.getPlaytimeForever() + " min, two weeks "
                                + g.getPlaytime2Weeks() + " min");
                        return;
                    }
                    Log.i(TAG, "Steam record " + when + ": RimWorld is not in the list of "
                            + body.getGamesCount() + " game(s)");
                } catch (Throwable e) {
                    Log.w(TAG, "Steam record " + when + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
                }
            }, "rd-steam-record");
            t.setDaemon(true);
            t.start();
        }

        private void sendPlaying(boolean on) {
            // The form ArchiSteamFarm sends: the "with data blob" message and the client's OS type.
            // Steam took no notice of the plain ClientGamesPlayed with a game id alone (Zomdroid,
            // 2026-12-11: no playing-session answer, "last played" unchanged).
            ClientMsgProtobuf<CMsgClientGamesPlayed.Builder> msg =
                    new ClientMsgProtobuf<>(CMsgClientGamesPlayed.class, EMsg.ClientGamesPlayedWithDataBlob);
            msg.getBody().setClientOsType(new LogOnDetails().getClientOSType().code());
            if (on) msg.getBody().addGamesPlayedBuilder().setGameId(RIMWORLD);
            client.send(msg);
        }

        private void fail(String message) {
            Listener l = listener;
            listener = null;
            if (l != null) l.onFailed(message);
        }
    }
}
