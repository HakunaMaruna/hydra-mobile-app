package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import android.app.AlertDialog;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.util.ThemePrefs;

/**
 * Home / welcome screen, short name <b>HG</b>.
 *
 * <ul>
 *   <li><b>Hydra brand banner</b> in static mode (single-color ring, no
 *       rotation — same as login/register), embedded in the shared card
 *       that also contains the buttons below.</li>
 *   <li>Two buttons: <b>Вход</b> + <b>Регистрация</b>.</li>
 *   <li>Runtime dark theme toggle, named <b>Noir</b>.</li>
 * </ul>
 */
public class HomeActivity extends BaseActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        HydraBrandView brand = findViewById(R.id.hydraBrand);
        brand.setStaticMode(true);
        brand.setEmbeddedMode(true);

        findViewById(R.id.btnLogin).setOnClickListener(v -> startActivity(new Intent(this, LoginActivity.class)));
        findViewById(R.id.btnRegister).setOnClickListener(v -> {
            Intent i = new Intent(this, LoginActivity.class);
            i.putExtra(LoginActivity.EXTRA_MODE, LoginActivity.MODE_REGISTER);
            startActivity(i);
        });

        bindThemeModeRow();
    }

    private void bindThemeModeRow() {
        View row = findViewById(R.id.themeModeRow);
        TextView value = findViewById(R.id.themeModeValue);
        Runnable refresh = () -> {
            if (value == null) return;
            String mode = ThemePrefs.getMode(this);
            int res = R.string.settings_theme_dark;
            if (ThemePrefs.MODE_AMOLED.equals(mode)) res = R.string.settings_theme_amoled;
            else if (ThemePrefs.MODE_LIGHT.equals(mode)) res = R.string.settings_theme_light;
            else if (ThemePrefs.MODE_SYSTEM.equals(mode)) res = R.string.settings_theme_system;
            value.setText(res);
        };
        refresh.run();
        if (row == null) return;
        row.setOnClickListener(v -> {
            String[] modes = {ThemePrefs.MODE_DARK, ThemePrefs.MODE_AMOLED, ThemePrefs.MODE_LIGHT, ThemePrefs.MODE_SYSTEM};
            CharSequence[] labels = {
                    getString(R.string.settings_theme_dark),
                    getString(R.string.settings_theme_amoled),
                    getString(R.string.settings_theme_light),
                    getString(R.string.settings_theme_system)
            };
            String cur = ThemePrefs.getMode(this);
            int checked = 0;
            for (int i = 0; i < modes.length; i++) if (modes[i].equals(cur)) { checked = i; break; }
            new AlertDialog.Builder(this)
                    .setTitle(R.string.settings_theme_dialog_title)
                    .setSingleChoiceItems(labels, checked, (d, which) -> {
                        String picked = modes[which];
                        d.dismiss();
                        if (!picked.equals(ThemePrefs.getMode(this))) {
                            ThemePrefs.setMode(this, picked);
                            recreate();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        });
    }
}
