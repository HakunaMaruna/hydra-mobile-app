package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.UnderlineSpan;
import android.text.method.LinkMovementMethod;
import android.util.Base64;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import com.haligali.messenger.BuildConfig;
import com.haligali.messenger.R;
import com.haligali.messenger.XmppDefaults;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.AccountSecurityApi;

import java.util.Locale;

/**
 * Single auth screen: Вход / Регистрация segmented modes on one surface
 * (Telegram-style entry: branding, compact server line, then the form).
 * The entered login survives mode switches; validation errors are cleared.
 * This activity is also the launcher entry (auto-login for saved accounts).
 */
public class LoginActivity extends BaseActivity {

    public static final String EXTRA_MODE = "authMode";
    public static final int MODE_LOGIN = 0;
    public static final int MODE_REGISTER = 1;

    // Public auth endpoints live on the landing domain (Caddy -> admin API).
    private static final String AUTH_BASE = "https://hydrachat.online";

    private EditText username, password, password2, captchaCode;
    private View password2Wrap, passwordWrap, segmentControl, captchaWrap, termsWrap;
    private CheckBox termsCheck;
    private ImageView captchaImage;
    private String captchaId;
    private Button actionBtn;
    private ProgressBar progress;
    private TextView status, tabLogin, tabRegister, forgotPassword;
    private int mode = MODE_LOGIN;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Saved-account auto-login: the form stays hidden and attempts repeat
    // until the server accepts — fields only reappear after explicit
    // logout (no saved account) or when the saved password cannot be
    // recovered (SecretBox decrypt failure, logged there).
    private static final int AUTO_LOGIN_MAX_ATTEMPTS = 40;
    private static final int AUTO_CHECK_MAX_FAILURES = 8;
    private static final long AUTO_CHECK_RETRY_MS = 15000L;
    private boolean autoLoginActive;
    private int autoAttempts;
    private boolean secondFactorCheckPassed;
    private String verifiedUser;
    private String verifiedPass;
    private int autoCheckFailures;
    private final Runnable autoRetry = () -> {
        if (autoLoginActive) doLogin(true);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_login);
        HydraBrandView brand = findViewById(R.id.hydraBrand);
        brand.setStaticMode(true);
        brand.setEmbeddedMode(true);

        username = findViewById(R.id.username);
        password = findViewById(R.id.password);
        password2 = findViewById(R.id.password2);
        password2Wrap = findViewById(R.id.password2Wrap);
        passwordWrap = findViewById(R.id.passwordWrap);
        segmentControl = findViewById(R.id.segmentControl);
        captchaWrap = findViewById(R.id.captchaWrap);
        captchaImage = findViewById(R.id.captchaImage);
        captchaCode = findViewById(R.id.captchaCode);
        View captchaRefresh = findViewById(R.id.captchaRefresh);
        if (captchaRefresh != null) captchaRefresh.setOnClickListener(v -> fetchCaptcha());
        if (captchaImage != null) captchaImage.setOnClickListener(v -> fetchCaptcha());
        termsWrap = findViewById(R.id.termsWrap);
        termsCheck = findViewById(R.id.termsCheck);
        TextView termsLabel = findViewById(R.id.termsLabel);
        if (termsLabel != null) {
            termsLabel.setText(buildTermsLabel());
            termsLabel.setMovementMethod(LinkMovementMethod.getInstance());
        }
        if (termsCheck != null) {
            termsCheck.setOnCheckedChangeListener((b, checked) -> {
                if (checked) {
                    b.animate().cancel();
                    b.setScaleX(1f);
                    b.setScaleY(1f);
                }
            });
        }
        if (termsWrap != null) {
            // Whole consent card is a comfortable touch target for the checkbox.
            termsWrap.setOnClickListener(v -> { if (termsCheck != null) termsCheck.toggle(); });
        }
        actionBtn = findViewById(R.id.login);
        progress = findViewById(R.id.loginProgress);
        status = findViewById(R.id.status);
        tabLogin = findViewById(R.id.tabLogin);
        tabRegister = findViewById(R.id.tabRegister);
        ImageButton passwordEye = findViewById(R.id.passwordEye);
        ImageButton password2Eye = findViewById(R.id.password2Eye);
        if (passwordEye != null) passwordEye.setOnClickListener(v -> togglePasswordVisibility(password, passwordEye));
        if (password2Eye != null) password2Eye.setOnClickListener(v -> togglePasswordVisibility(password2, password2Eye));

        tabLogin.setOnClickListener(v -> setMode(MODE_LOGIN));
        tabRegister.setOnClickListener(v -> setMode(MODE_REGISTER));
        actionBtn.setOnClickListener(v -> doAction());
        forgotPassword = findViewById(R.id.forgotPassword);
        if (forgotPassword != null) forgotPassword.setOnClickListener(v -> showForgotPasswordDialog());
        android.view.View.OnKeyListener enter = (v, keyCode, event) -> {
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                    && (keyCode == android.view.KeyEvent.KEYCODE_ENTER
                        || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                doAction();
                return true;
            }
            return false;
        };
        username.setOnKeyListener(enter);
        password.setOnKeyListener(enter);
        password2.setOnKeyListener(enter);
        captchaCode.setOnKeyListener(enter);

        int initialMode = getIntent() != null
                ? getIntent().getIntExtra(EXTRA_MODE, MODE_LOGIN) : MODE_LOGIN;
        setMode(initialMode == MODE_REGISTER ? MODE_REGISTER : MODE_LOGIN);

        XmppManager xmpp = XmppManager.get(this);
        if (xmpp.hasSavedAccount()) {
            username.setText(XmppManager.displayName(xmpp.savedUsername()));
            String savedPw = xmpp.savedPassword();
            if (savedPw != null && !savedPw.isEmpty()) {
                password.setText(savedPw);
                // auto-login (login mode only): form hidden, retries until success
                if (mode == MODE_LOGIN) startAutoLogin();
            }
        } else {
            // Keep the login prefilled after a saved account was invalidated
            // (e.g. password changed on the server) so the user only re-types
            // the password instead of the whole login.
            String savedUser = xmpp.savedUsername();
            if (savedUser != null && !savedUser.isEmpty()) {
                username.setText(XmppManager.displayName(savedUser));
            } else if (mode == MODE_LOGIN
                    && ("alice".equals(BuildConfig.TEST_USER) || "bob".equals(BuildConfig.TEST_USER))) {
                // Pre-filled test login exists only in the alice/bob test builds.
                username.setText(BuildConfig.TEST_USER);
            }
        }
    }

    private void setMode(int newMode) {
        mode = newMode;
        // Clear validation noise, keep what the user already typed.
        username.setError(null);
        password.setError(null);
        password2.setError(null);
        status.setText("");
        status.setVisibility(View.GONE);

        boolean register = mode == MODE_REGISTER;
        if (register) {
            password2Wrap.setVisibility(View.VISIBLE);
            password2Wrap.setAlpha(0f);
            password2Wrap.animate().alpha(1f).setDuration(180).start();
        } else {
            password2Wrap.setVisibility(View.GONE);
        }
        if (captchaWrap != null) {
            captchaWrap.setVisibility(register ? View.VISIBLE : View.GONE);
            if (register && captchaId == null) fetchCaptcha();
        }
        if (termsWrap != null) termsWrap.setVisibility(register ? View.VISIBLE : View.GONE);
        if (forgotPassword != null) forgotPassword.setVisibility(register ? View.GONE : View.VISIBLE);
        if (captchaCode != null) captchaCode.setError(null);
        actionBtn.setText(register ? R.string.btn_create_account : R.string.btn_login);
        int on = ContextCompat.getColor(this, R.color.text_primary);
        int off = ContextCompat.getColor(this, R.color.text_secondary);
        tabLogin.setTextColor(register ? off : on);
        tabRegister.setTextColor(register ? on : off);
        tabLogin.setBackgroundResource(register ? 0 : R.drawable.bg_button);
        tabRegister.setBackgroundResource(register ? R.drawable.bg_button : 0);
    }

    private void togglePasswordVisibility(EditText field, ImageButton eye) {
        int type = field.getInputType();
        // TYPE_TEXT_VARIATION_VISIBLE_PASSWORD (0x90) contains the
        // TYPE_TEXT_VARIATION_PASSWORD bit (0x10), so a plain AND test was true
        // for a hidden password too: the eye only ever re-hid the field. Match
        // the whole variation instead.
        boolean visible = (type & InputType.TYPE_MASK_VARIATION)
                == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        int variation = visible ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        field.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        // Changing the input type resets the caret and may drop focus; put the
        // caret back at the end and keep the keyboard open.
        if (field.getText() != null) field.setSelection(field.getText().length());
        field.requestFocus();
        eye.setSelected(!visible);
        eye.setAlpha(!visible ? 1f : 0.55f);
        eye.setContentDescription(getString(!visible ? R.string.auth_hide_password : R.string.auth_show_password));
        com.haligali.messenger.util.DiagLog.i("AUTH", "password visibility=" + !visible
                + " for " + (field.getId() == R.id.password ? "password" : "password2"));
    }

    private void doAction() {
        if (mode == MODE_REGISTER) doRegister();
        else doLogin();
    }

    private void setWorking(boolean working) {
        actionBtn.setEnabled(!working);
        actionBtn.setVisibility(working ? View.INVISIBLE : View.VISIBLE);
        if (progress != null) progress.setVisibility(working ? View.VISIBLE : View.GONE);
        if (working) {
            status.setText(getString(R.string.working));
            status.setVisibility(View.VISIBLE);
        }
    }

    private void showStatus(String text) {
        status.setText(text);
        status.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void enterChats() {
        Intent i = new Intent(this, ChatsActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }

    private void startAutoLogin() {
        autoLoginActive = true;
        autoAttempts = 0;
        autoCheckFailures = 0;
        secondFactorCheckPassed = false;
        verifiedUser = null;
        verifiedPass = null;
        if (segmentControl != null) segmentControl.setVisibility(View.GONE);
        username.setVisibility(View.GONE);
        if (passwordWrap != null) passwordWrap.setVisibility(View.GONE);
        password2Wrap.setVisibility(View.GONE);
        if (captchaWrap != null) captchaWrap.setVisibility(View.GONE);
        if (termsWrap != null) termsWrap.setVisibility(View.GONE);
        if (forgotPassword != null) forgotPassword.setVisibility(View.GONE);
        doLogin(true);
    }

    private void showAuthForm() {
        if (segmentControl != null) segmentControl.setVisibility(View.VISIBLE);
        username.setVisibility(View.VISIBLE);
        if (passwordWrap != null) passwordWrap.setVisibility(View.VISIBLE);
        password2Wrap.setVisibility(mode == MODE_REGISTER ? View.VISIBLE : View.GONE);
        if (captchaWrap != null) {
            captchaWrap.setVisibility(mode == MODE_REGISTER ? View.VISIBLE : View.GONE);
        }
        if (termsWrap != null) {
            termsWrap.setVisibility(mode == MODE_REGISTER ? View.VISIBLE : View.GONE);
        }
        if (forgotPassword != null) {
            forgotPassword.setVisibility(mode == MODE_LOGIN ? View.VISIBLE : View.GONE);
        }
    }

    private void doLogin() {
        doLogin(false);
    }

    private void doLogin(final boolean auto) {
        if (auto) autoAttempts++;
        String user = stripDomain(username.getText().toString().trim()).toLowerCase(Locale.ROOT);
        String pass = password.getText().toString();

        if (user.isEmpty() || pass.isEmpty()) {
            if (user.isEmpty()) username.setError(getString(R.string.err_fields));
            if (pass.isEmpty()) password.setError(getString(R.string.err_fields));
            return;
        }

        setWorking(true);

        // built-in server; user gives only the part before '@'
        XmppManager xm = XmppManager.get(this);
        if (!auto) {
            secondFactorCheckPassed = false;
            verifiedUser = null;
            verifiedPass = null;
            autoCheckFailures = 0;
            String saved = xm.savedUsername();
            int at = saved.indexOf('@');
            String savedLocal = (at >= 0 ? saved.substring(0, at) : saved)
                    .trim().toLowerCase(Locale.ROOT);
            // Manual login to a different account (or after a stale in-memory
            // session) must not inherit the previous user's chats/profile.
            if (!xm.hasSavedAccount() || !savedLocal.equals(user)) {
                xm.resetLocalAccountData();
            }
        }
        // Check whether the account requires a TOTP/backup code before opening
        // the session. Fail closed: any auth-API failure (network, 5xx,
        // rate limit, unknown error) must never bypass the second factor.
        // After a successful check, auto-login retries go straight to XMPP so
        // they do not burn the login/check rate limit.
        if (auto && secondFactorCheckPassed
                && user.equals(verifiedUser) && pass.equals(verifiedPass)) {
            connectXmpp(user, pass, true);
            return;
        }
        checkSecondFactorAndLogin(user, pass, auto);
    }

    private void checkSecondFactorAndLogin(final String user, final String pass, final boolean auto) {
        new Thread(() -> {
            final AccountSecurityApi.Result r = AccountSecurityApi.loginCheck(user, pass);
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                final boolean rateLimited = "rate_limited".equals(r.error) || r.status == 429;
                if (r.isNetworkError() || r.status >= 500 || rateLimited) {
                    int msgRes = r.status >= 500 ? R.string.security_err_server
                            : (rateLimited ? R.string.security_err_rate_limited
                            : R.string.security_err_network);
                    if (handleAutoCheckFailure(auto, msgRes)) return;
                    stopAutoShowForm();
                    showStatus(getString(msgRes));
                    return;
                }
                // login/check must return an explicit {"ok": true}; an empty
                // or malformed 2xx response is never a reason to open a session.
                final boolean strictOk = r.ok && r.parsed && r.json.optBoolean("ok", false);
                if (strictOk) {
                    autoCheckFailures = 0;
                    if (r.json.optBoolean("totpRequired", false)) {
                        secondFactorCheckPassed = false;
                        verifiedUser = null;
                        verifiedPass = null;
                        if (auto) {
                            autoLoginActive = false;
                            ui.removeCallbacks(autoRetry);
                            showAuthForm();
                        }
                        setWorking(false);
                        showStatus(null);
                        showLoginTotpDialog(user, pass, auto);
                    } else {
                        secondFactorCheckPassed = true;
                        verifiedUser = user;
                        verifiedPass = pass;
                        connectXmpp(user, pass, auto);
                    }
                    return;
                }
                stopAutoShowForm();
                if ("invalid_credentials".equals(r.error)) {
                    password.setText("");
                    showStatus(getString(R.string.security_err_invalid_credentials));
                } else {
                    showStatus(getString(R.string.security_err_generic));
                }
            });
        }, "hg-login-check").start();
    }

    /**
     * Retries transient login/check failures for auto-login with a 15s delay.
     * Returns true when a retry was scheduled; never bypasses the 2FA check.
     */
    private boolean handleAutoCheckFailure(boolean auto, int msgRes) {
        if (!auto || !autoLoginActive) return false;
        secondFactorCheckPassed = false;
        verifiedUser = null;
        verifiedPass = null;
        autoCheckFailures++;
        if (autoCheckFailures >= AUTO_CHECK_MAX_FAILURES
                || autoAttempts >= AUTO_LOGIN_MAX_ATTEMPTS) {
            return false;
        }
        setWorking(true);
        showStatus(getString(msgRes));
        ui.removeCallbacks(autoRetry);
        ui.postDelayed(autoRetry, AUTO_CHECK_RETRY_MS);
        return true;
    }

    /** Stops auto-login retries and reveals the form with a manual retry path. */
    private void stopAutoShowForm() {
        autoLoginActive = false;
        ui.removeCallbacks(autoRetry);
        secondFactorCheckPassed = false;
        verifiedUser = null;
        verifiedPass = null;
        setWorking(false);
        showAuthForm();
    }

    private void connectXmpp(final String user, final String pass, final boolean auto) {
        XmppManager xm = XmppManager.get(this);
        xm.connectAndLogin(user, pass, (ok, error) -> ui.post(() -> {
            if (ok) {
                autoLoginActive = false;
                ui.removeCallbacks(autoRetry);
                setWorking(false);
                enterChats();
            } else if (auto && autoLoginActive && autoAttempts < AUTO_LOGIN_MAX_ATTEMPTS
                    && !XmppManager.isAuthError(error)) {
                // Transient failure right after update/cold start: keep the
                // form hidden and retry instead of asking to log in again.
                setWorking(true);
                ui.postDelayed(autoRetry, 3000);
            } else {
                stopAutoShowForm();
                if (XmppManager.isAuthError(error)) {
                    password.setText("");
                }
                showStatus(getString(R.string.err_connect, error == null ? "?" : error));
            }
        }));
    }

    // ---------------- 2FA login step ----------------

    private void showLoginTotpDialog(final String user, final String pass, final boolean auto) {
        android.widget.LinearLayout root = loginModalRoot();
        loginModalTitle(root, getString(R.string.security_login_code_title));
        loginModalText(root, getString(R.string.security_login_code_desc));
        android.widget.EditText code = loginModalField(root,
                getString(R.string.security_login_code_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, 20);
        TextView err = loginModalError(root);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(root).create();
        TextView cancel = loginModalButton(root, getString(R.string.security_cancel), false,
                v -> { dialog.dismiss(); showStatus(null); showAuthForm(); });
        TextView confirm = loginModalButton(root, getString(R.string.security_login_code_action), true, null);
        root.removeView(confirm);
        root.addView(confirm, root.indexOfChild(cancel));
        confirm.setOnClickListener(v -> {
            String c = code.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (c.isEmpty()) {
                err.setText(R.string.security_err_invalid_code); err.setVisibility(View.VISIBLE); return;
            }
            confirm.setEnabled(false);
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.loginVerify(user, pass, c);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        autoLoginActive = false;
                        ui.removeCallbacks(autoRetry);
                        setWorking(true);
                        connectXmpp(user, pass, auto);
                    } else {
                        confirm.setEnabled(true);
                        err.setText(loginErrorText(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-login-verify").start();
        });
        showLoginModal(dialog);
    }

    private String loginErrorText(String error) {
        if (error == null) error = "";
        switch (error) {
            case "invalid_code": return getString(R.string.security_err_invalid_code);
            case "invalid_credentials": return getString(R.string.security_err_invalid_credentials);
            case "rate_limited": return getString(R.string.security_err_rate_limited);
            case "network": return getString(R.string.security_err_network);
            default: return getString(R.string.security_err_generic);
        }
    }

    // ---------------- Forgot password / reset ----------------

    private void showForgotPasswordDialog() {
        android.widget.LinearLayout root = loginModalRoot();
        loginModalTitle(root, getString(R.string.security_forgot_title));
        loginModalText(root, getString(R.string.security_forgot_desc));
        android.widget.EditText identifier = loginModalField(root,
                getString(R.string.security_forgot_identifier_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 254);
        String prefill = username.getText().toString().trim();
        if (!prefill.isEmpty()) identifier.setText(prefill);
        TextView err = loginModalError(root);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(root).create();
        TextView cancel = loginModalButton(root, getString(R.string.security_cancel), false,
                v -> dialog.dismiss());
        TextView send = loginModalButton(root, getString(R.string.security_forgot_send), true, null);
        root.removeView(send);
        root.addView(send, root.indexOfChild(cancel));
        send.setOnClickListener(v -> {
            final String id = identifier.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (id.isEmpty()) {
                err.setText(R.string.security_err_fields); err.setVisibility(View.VISIBLE); return;
            }
            send.setEnabled(false);
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.forgotPassword(id);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_forgot_sent, Toast.LENGTH_LONG).show();
                        showResetPasswordDialog(id);
                    } else {
                        send.setEnabled(true);
                        err.setText(loginErrorText(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-forgot-password").start();
        });
        showLoginModal(dialog);
    }

    private void showResetPasswordDialog(final String identifier) {
        android.widget.LinearLayout root = loginModalRoot();
        loginModalTitle(root, getString(R.string.security_reset_title));
        loginModalText(root, getString(R.string.security_reset_desc));
        android.widget.EditText code = loginModalField(root,
                getString(R.string.security_reset_code_hint), InputType.TYPE_CLASS_NUMBER, 6);
        int pwType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        android.widget.EditText next = loginModalField(root,
                getString(R.string.security_new_password), pwType, 256);
        android.widget.EditText confirm = loginModalField(root,
                getString(R.string.security_confirm_password), pwType, 256);
        TextView err = loginModalError(root);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(root).create();
        TextView cancel = loginModalButton(root, getString(R.string.security_cancel), false,
                v -> dialog.dismiss());
        TextView reset = loginModalButton(root, getString(R.string.security_reset_action), true, null);
        root.removeView(reset);
        root.addView(reset, root.indexOfChild(cancel));
        reset.setOnClickListener(v -> {
            String c = code.getText().toString().trim();
            String p1 = next.getText().toString();
            String p2 = confirm.getText().toString();
            err.setVisibility(View.GONE);
            if (c.length() != 6 || p1.isEmpty() || p2.isEmpty()) {
                err.setText(R.string.security_err_fields); err.setVisibility(View.VISIBLE); return;
            }
            if (!isStrongPassword(p1)) {
                err.setText(R.string.security_err_weak_password); err.setVisibility(View.VISIBLE); return;
            }
            if (!p1.equals(p2)) {
                err.setText(R.string.security_err_password_mismatch); err.setVisibility(View.VISIBLE); return;
            }
            reset.setEnabled(false);
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.resetPassword(identifier, c, p1);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_reset_done, Toast.LENGTH_LONG).show();
                        password.setText("");
                    } else {
                        reset.setEnabled(true);
                        err.setText(loginErrorText(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-reset-password").start();
        });
        showLoginModal(dialog);
    }

    /** Same rule as backend: 8..256 chars with at least one letter and one digit. */
    private boolean isStrongPassword(String p) {
        if (p == null || p.length() < 8 || p.length() > 256) return false;
        boolean letter = false, digit = false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.isLetter(c)) letter = true;
            else if (Character.isDigit(c)) digit = true;
        }
        return letter && digit;
    }

    // ---------------- Shared modal helpers ----------------

    private int loginDp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private android.widget.LinearLayout loginModalRoot() {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_glass_dialog);
        int p = loginDp(20);
        root.setPadding(p, p, p, p);
        return root;
    }

    private void loginModalTitle(android.widget.LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        t.setTextAppearance(R.style.TextAppearance_HG_Title);
        root.addView(t);
    }

    private void loginModalText(android.widget.LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        t.setTextAppearance(R.style.TextAppearance_HG_Body);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = loginDp(6);
        root.addView(t, lp);
    }

    private android.widget.EditText loginModalField(android.widget.LinearLayout root, String hint,
                                                    int inputType, int maxLength) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        if (maxLength > 0) e.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(maxLength)});
        e.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        e.setHintTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        e.setTextAppearance(R.style.TextAppearance_HG_BodyLarge);
        e.setBackgroundResource(R.drawable.bg_field);
        int p = loginDp(14);
        e.setPadding(p, p, p, p);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = loginDp(10);
        root.addView(e, lp);
        return e;
    }

    private TextView loginModalError(android.widget.LinearLayout root) {
        TextView t = new TextView(this);
        t.setTextColor(ContextCompat.getColor(this, R.color.hg_danger));
        t.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
        t.setVisibility(View.GONE);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = loginDp(8);
        root.addView(t, lp);
        return t;
    }

    private TextView loginModalButton(android.widget.LinearLayout root, String text, boolean primary,
                                      View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setGravity(android.view.Gravity.CENTER);
        b.setMinHeight(loginDp(46));
        b.setPadding(loginDp(12), loginDp(10), loginDp(12), loginDp(10));
        b.setBackgroundResource(primary ? R.drawable.bg_modal_button_primary : R.drawable.bg_modal_button);
        b.setTextColor(ContextCompat.getColor(this,
                primary ? R.color.hg_primary_text : R.color.text_primary));
        b.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
        b.setClickable(true);
        b.setFocusable(true);
        if (click != null) b.setOnClickListener(click);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = loginDp(10);
        root.addView(b, lp);
        return b;
    }

    private void showLoginModal(androidx.appcompat.app.AlertDialog d) {
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int width = Math.min(loginDp(380), screenW - loginDp(32));
            d.getWindow().setLayout(Math.max(0, width), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    @Override protected void onDestroy() {
        autoLoginActive = false;
        ui.removeCallbacks(autoRetry);
        super.onDestroy();
    }

    /** "Я соглашаюсь с [Пользовательским соглашением]" — link opens the modal. */
    private CharSequence buildTermsLabel() {
        String prefix = getString(R.string.auth_terms_agree_prefix);
        if (!prefix.isEmpty() && !Character.isWhitespace(prefix.charAt(prefix.length() - 1))) {
            prefix = prefix + " ";
        }
        String link = getString(R.string.auth_terms_link);
        String full = prefix + link;
        SpannableString span = new SpannableString(full);
        int start = prefix.length();
        span.setSpan(new UnderlineSpan(), start, full.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        span.setSpan(new ClickableSpan() {
            @Override public void onClick(View widget) { showTermsDialog(); }
            @Override public void updateDrawState(android.text.TextPaint ds) {
                super.updateDrawState(ds);
                ds.setColor(ContextCompat.getColor(LoginActivity.this, R.color.hg_primary_text));
                ds.setUnderlineText(true);
            }
        }, start, full.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    /** Agreement modal: header with the standard close button + scrollable text. */
    private void showTermsDialog() {
        if (isFinishing() || isDestroyed()) return;
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, 0);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText(R.string.auth_terms_title);
        title.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        title.setTextSize(18f);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        root.addView(header);

        TextView body = new TextView(this);
        body.setText(getString(R.string.auth_terms_text));
        body.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        body.setTextSize(14f);
        body.setLineSpacing(0f, 1.3f);
        body.setPadding(0, (int) (12 * density), 0, pad);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (340 * density)));
        scroll.addView(body);
        root.addView(scroll);

        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(root)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, dlg::dismiss);
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void fetchCaptcha() {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(AUTH_BASE + "/api/auth/captcha").openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("Accept", "application/json");
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject o = new JSONObject(sb.toString());
                final String id = o.optString("id", "");
                byte[] png = Base64.decode(o.optString("image", ""), Base64.DEFAULT);
                final Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed() || bmp == null || id.isEmpty()) return;
                    captchaId = id;
                    captchaImage.setImageBitmap(bmp);
                    captchaCode.setText("");
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (!isFinishing() && !isDestroyed() && mode == MODE_REGISTER) {
                        showStatus(getString(R.string.auth_captcha_load_failed));
                    }
                });
            }
        }, "auth-captcha").start();
    }

    private void doRegister() {
        String user = stripDomain(username.getText().toString().trim()).toLowerCase(Locale.ROOT);
        String pass = password.getText().toString();
        String pass2 = password2.getText().toString();

        String err = validateUsername(user);
        if (err != null) { username.setError(err); showStatus(err); return; }
        if (pass.isEmpty()) { password.setError(getString(R.string.err_fields)); return; }
        if (pass.length() < 6) {
            String m = getString(R.string.err_password_short);
            password.setError(m);
            showStatus(m);
            return;
        }
        if (!pass.equals(pass2)) {
            String m = getString(R.string.err_password_match);
            password2.setError(m);
            showStatus(m);
            return;
        }
        // Mandatory consent: registration only after ticking the agreement.
        if (termsCheck != null && !termsCheck.isChecked()) {
            String m = getString(R.string.auth_terms_required);
            showStatus(m);
            termsCheck.requestFocus();
            termsCheck.animate().scaleX(1.35f).scaleY(1.35f).setDuration(120)
                    .withEndAction(() -> termsCheck.animate().scaleX(1f).scaleY(1f)
                            .setDuration(180).start()).start();
            return;
        }

        // The picture shows upper-case letters: normalize whatever was typed.
        String code = captchaCode.getText() != null
                ? captchaCode.getText().toString().trim().toUpperCase(Locale.ROOT) : "";
        if (captchaId == null || captchaId.isEmpty() || code.isEmpty()) {
            captchaCode.setError(getString(R.string.auth_captcha_bad));
            showStatus(getString(R.string.auth_captcha_bad));
            fetchCaptcha();
            return;
        }

        setWorking(true);

        // Accounts are created only by the server endpoint (image captcha +
        // rate limits); raw XMPP in-band registration is disabled there.
        final String captchaIdAtSubmit = captchaId;
        new Thread(() -> {
            String serverError = null;
            int statusCode = 0;
            try {
                JSONObject body = new JSONObject();
                body.put("username", user);
                body.put("password", pass);
                body.put("captcha_id", captchaIdAtSubmit);
                body.put("captcha", code);
                HttpURLConnection c = (HttpURLConnection) new URL(AUTH_BASE + "/api/auth/register").openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Accept", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                statusCode = c.getResponseCode();
                java.io.InputStream stream = statusCode >= 200 && statusCode < 300
                        ? c.getInputStream() : c.getErrorStream();
                StringBuilder sb = new StringBuilder();
                if (stream != null) {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                }
                try {
                    serverError = new JSONObject(sb.toString()).optString("error", null);
                } catch (Throwable ignored) {}
                c.disconnect();
            } catch (Throwable t) {
                serverError = "network";
            }
            final String errKey = serverError;
            final int codeAtSubmit = statusCode;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                captchaId = null;
                if (codeAtSubmit >= 200 && codeAtSubmit < 300) {
                    // Account created server-side: wipe any previous account's
                    // local data before logging in as the new user.
                    XmppManager xm = XmppManager.get(this);
                    xm.resetLocalAccountData();
                    xm.connectAndLogin(user, pass, (ok, error) -> ui.post(() -> {
                        setWorking(false);
                        if (ok) {
                            enterChats();
                        } else {
                            showStatus(getString(R.string.err_connect, error == null ? "?" : error));
                        }
                    }));
                    return;
                }
                setWorking(false);
                String msg;
                if ("bad_captcha".equals(errKey)) {
                    captchaCode.setError(getString(R.string.auth_captcha_bad));
                    msg = getString(R.string.auth_captcha_bad);
                } else if ("login_taken".equals(errKey)) {
                    msg = getString(R.string.err_login_taken);
                } else if ("rate_limited".equals(errKey)) {
                    msg = getString(R.string.auth_rate_limited);
                } else if ("bad_password".equals(errKey)) {
                    msg = getString(R.string.err_password_short);
                } else {
                    msg = getString(R.string.err_register, errKey == null ? "network" : errKey);
                }
                showStatus(msg);
                fetchCaptcha();
            });
        }, "auth-register").start();
    }

    private String validateUsername(String user) {
        if (user == null || user.trim().isEmpty()) return getString(R.string.err_username_empty);
        String u = com.haligali.messenger.util.Usernames.normalize(user);
        // The _bot suffix is reserved for BotFather-issued bot accounts.
        if (u.endsWith("_bot")) return getString(R.string.err_username_bot_suffix);
        if (u.length() < 3) return getString(R.string.err_username_short);
        if (u.length() > 30) return getString(R.string.err_username_long);
        if (!u.matches("[a-z0-9_]+")) return getString(R.string.err_username_chars);
        if (!u.matches("[a-z][a-z0-9_]*")) return getString(R.string.err_username_start);
        if (com.haligali.messenger.util.Usernames.isReserved(u)) return getString(R.string.err_username_reserved);
        return null;
    }

    private static String stripDomain(String s) {
        int at = s.indexOf('@');
        return at >= 0 ? s.substring(0, at) : s;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
