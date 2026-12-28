package com.rimdroid.steam;

import android.content.Context;

import com.rimdroid.R;

import java.util.concurrent.CompletableFuture;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.IAuthenticator;
import in.dragonbra.javasteam.steam.authentication.SteamAuthentication;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;

/**
 * The Steam sign-in of one download, one Cloud sync or one play session, including its reconnects
 * (ported from Zomdroid). Either the remembered sign-in ({@link #saved}) or a login and password
 * ({@link #credentials}); with "Remember" ticked, the token Steam issues is kept after the first
 * successful logon ({@link #logonSucceeded}), never the password.
 */
public final class SteamLogin {
    /** Steam Guard, when the account is not approved in Steam Mobile. */
    public interface Guard {
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
    }

    private final Context context;
    private final String username;
    private String password;
    private final boolean remember;
    private final long revision;
    private final SteamSessionStore.Session saved;
    private volatile SteamSessionStore.Session token;
    private boolean rememberAttempted;

    private SteamLogin(Context context, String username, String password, boolean remember,
                       SteamSessionStore.Session saved, SteamSessionStore.Session token) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.username = username;
        this.password = password;
        this.remember = remember;
        this.saved = saved;
        this.token = token;
        this.revision = SteamSessionStore.revision();
    }

    public static SteamLogin credentials(Context context, String username, String password, boolean remember) {
        return new SteamLogin(context, username, password, remember, null, null);
    }

    /** The remembered sign-in, or null. */
    public static SteamLogin saved(Context context) {
        SteamSessionStore.Session session = SteamSessionStore.current(context);
        return session == null ? null : new SteamLogin(context, session.account, null, false, session, session);
    }

    /** A token handed over from another process of the app (the game's), not remembered here. */
    static SteamLogin handedOver(Context context, String account, String token) {
        return new SteamLogin(context, account, null, false, null, new SteamSessionStore.Session(account, token));
    }

    /** Read the remembered sign-in again: another process of the app may have changed it. */
    static void reload() { SteamSessionStore.reload(); }

    public static boolean forget(Context context) { return SteamSessionStore.forget(context); }

    public String accountName() { return token != null ? token.account : username; }

    public boolean isRemembered() { return saved != null; }

    public boolean hasToken() { return token != null; }

    String tokenAccount() { return token != null ? token.account : null; }

    String tokenValue() { return token != null ? token.token : null; }

    /**
     * The password sign-in, unless a token is already known (remembered, or from an earlier connection
     * of this login): approved in Steam Mobile, the Steam Guard code as a fallback. Blocks.
     * {@code onApprove} runs once Steam waits for the player's approval.
     */
    public void authenticate(SteamClient client, Guard guard, Runnable onApprove) throws Exception {
        if (token != null) return;
        AuthSessionDetails details = new AuthSessionDetails();
        details.username = username;
        details.password = password;
        details.persistentSession = remember;
        details.deviceFriendlyName = "RimDroid";
        details.authenticator = new IAuthenticator() {
            @Override public CompletableFuture<Boolean> acceptDeviceConfirmation() {
                return CompletableFuture.completedFuture(true);
            }
            @Override public CompletableFuture<String> getDeviceCode(boolean wrong) {
                return code(wrong, null);
            }
            @Override public CompletableFuture<String> getEmailCode(String email, boolean wrong) {
                return code(wrong, email);
            }
            private CompletableFuture<String> code(boolean wrong, String email) {
                return guard != null ? guard.requestSteamGuardCode(wrong, email)
                        : CompletableFuture.completedFuture("");
            }
        };
        CredentialsAuthSession auth = new SteamAuthentication(client).beginAuthSessionViaCredentials(details).get();
        if (onApprove != null) onApprove.run();
        AuthPollResult poll = auth.pollingWaitForResult().get();
        token = new SteamSessionStore.Session(poll.getAccountName(), poll.getRefreshToken());
        password = null;
    }

    /** The logon with the token; {@link #authenticate} first. */
    public LogOnDetails logOnDetails(int loginId) {
        LogOnDetails details = new LogOnDetails();
        details.setUsername(token.account);
        details.setAccessToken(token.token);
        details.setShouldRememberPassword(remember || saved != null);
        details.setLoginID(loginId);
        return details;
    }

    /** After a successful logon: with "Remember", saves the sign-in; says so, or why not (null: nothing to say). */
    public String logonSucceeded() {
        if (!remember || rememberAttempted || context == null) return null;
        rememberAttempted = true;
        return SteamSessionStore.remember(context, revision, token)
                ? context.getString(R.string.steam_session_saved)
                : context.getString(R.string.steam_session_save_failed);
    }

    /** A refused logon: a remembered sign-in Steam no longer takes is forgotten. The message to show. */
    public String logonRejected(EResult result) {
        if (saved != null && requiresNewLogin(result) && context != null) {
            SteamSessionStore.reject(context, saved);
            return context.getString(R.string.steam_session_sign_in_again);
        }
        return "logOn failed: " + result;
    }

    public static String authError(Throwable failure) {
        Throwable cause = failure instanceof java.util.concurrent.ExecutionException && failure.getCause() != null
                ? failure.getCause() : failure;
        if (cause instanceof in.dragonbra.javasteam.steam.authentication.AuthenticationException)
            return ((in.dragonbra.javasteam.steam.authentication.AuthenticationException) cause).getResult().toString();
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message != null ? ": " + message : "");
    }

    static boolean requiresNewLogin(EResult result) {
        return result == EResult.Expired || result == EResult.Revoked
                || result == EResult.InvalidPassword || result == EResult.CachedCredentialInvalid
                || result == EResult.RequirePasswordReEntry || result == EResult.AccessDenied
                || result == EResult.AccountLogonDenied || result == EResult.AccountLoginDeniedNeedTwoFactor;
    }
}
