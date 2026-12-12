package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.BuildConfig;
import com.haligali.messenger.R;
import com.haligali.messenger.XmppDefaults;
import com.haligali.messenger.XmppManager;

import java.util.Locale;

/**
 * Single auth screen: Вход / Регистрация segmented modes on one surface
 * (Telegram-style entry: branding, compact server line, then the form).
 * The entered login survives mode switches; validation errors are cleared.
 * This activity is also the launcher entry (auto-login for saved accounts).
 */
public class LoginActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "authMode";
    public static final int MODE_LOGIN = 0;
    public static final int MODE_REGISTER = 1;

    private EditText username, password, password2;
    private View password2Wrap, passwordWrap, segmentControl;
    private Button actionBtn;
    private ProgressBar progress;
    private TextView status, tabLogin, tabRegister;
    private int mode = MODE_LOGIN;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Saved-account auto-login: the form stays hidden and attempts repeat
    // until the server accepts — fields only reappear after explicit
    // logout (no saved account) or when the saved password cannot be
    // recovered (SecretBox decrypt failure, logged there).
    private static final int AUTO_LOGIN_MAX_ATTEMPTS = 40;
    private boolean autoLoginActive;
    private int autoAttempts;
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
        } else if (mode == MODE_LOGIN) {
            username.setText(BuildConfig.TEST_USER); // pre-filled test login for the alice/bob test build
            password.setText("123456"); // TEST-ONLY demo password; server account set to match. NOT for production.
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
        actionBtn.setText(register ? R.string.btn_create_account : R.string.btn_login);
        int on = ContextCompat.getColor(this, R.color.white);
        int off = ContextCompat.getColor(this, R.color.text_secondary);
        tabLogin.setTextColor(register ? off : on);
        tabRegister.setTextColor(register ? on : off);
        tabLogin.setBackgroundResource(register ? 0 : R.drawable.bg_button);
        tabRegister.setBackgroundResource(register ? R.drawable.bg_button : 0);
    }

    private void togglePasswordVisibility(EditText field, ImageButton eye) {
        boolean visible = (field.getInputType() & InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) != 0;
        field.setInputType(InputType.TYPE_CLASS_TEXT
                | (visible ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                           : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        eye.setSelected(!visible);
        eye.setAlpha(!visible ? 1f : 0.55f);
        eye.setContentDescription(getString(!visible ? R.string.auth_hide_password : R.string.auth_show_password));
        if (field.getText() != null) field.setSelection(field.getText().length());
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
        if (segmentControl != null) segmentControl.setVisibility(View.GONE);
        username.setVisibility(View.GONE);
        if (passwordWrap != null) passwordWrap.setVisibility(View.GONE);
        password2Wrap.setVisibility(View.GONE);
        doLogin(true);
    }

    private void showAuthForm() {
        if (segmentControl != null) segmentControl.setVisibility(View.VISIBLE);
        username.setVisibility(View.VISIBLE);
        if (passwordWrap != null) passwordWrap.setVisibility(View.VISIBLE);
        password2Wrap.setVisibility(mode == MODE_REGISTER ? View.VISIBLE : View.GONE);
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
        XmppManager.get(this).connectAndLogin(user, pass, (ok, error) -> ui.post(() -> {
            if (ok) {
                autoLoginActive = false;
                ui.removeCallbacks(autoRetry);
                setWorking(false);
                enterChats();
            } else if (auto && autoLoginActive && autoAttempts < AUTO_LOGIN_MAX_ATTEMPTS) {
                // Transient failure right after update/cold start: keep the
                // form hidden and retry instead of asking to log in again.
                setWorking(true);
                ui.postDelayed(autoRetry, 3000);
            } else {
                autoLoginActive = false;
                setWorking(false);
                showAuthForm();
                showStatus(getString(R.string.err_connect, error == null ? "?" : error));
            }
        }));
    }

    @Override protected void onDestroy() {
        autoLoginActive = false;
        ui.removeCallbacks(autoRetry);
        super.onDestroy();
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

        setWorking(true);

        // built-in server; user creates only the part before '@'
        XmppManager.get(this).register(user, pass, (ok, error) -> ui.post(() -> {
            setWorking(false);
            if (ok) {
                enterChats();
            } else {
                String msg;
                String e = error == null ? "" : error.toLowerCase(Locale.ROOT);
                if (e.contains("conflict") || e.contains("409") || e.contains("already") || e.contains("exists") || e.contains("not-acceptable")) {
                    msg = getString(R.string.err_login_taken);
                } else if ("XEP-0077".equals(error)) {
                    msg = getString(R.string.err_no_server_reg);
                } else {
                    msg = getString(R.string.err_register, error == null ? "?" : error);
                }
                showStatus(msg);
            }
        }));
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
