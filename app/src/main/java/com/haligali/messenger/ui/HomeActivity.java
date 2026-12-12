package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;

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
public class HomeActivity extends AppCompatActivity {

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

        SwitchCompat noir = findViewById(R.id.noirSwitch);
        noir.setChecked(ThemePrefs.isNoir(this));
        noir.setOnCheckedChangeListener((buttonView, isChecked) -> {
            ThemePrefs.setNoir(this, isChecked);
            recreate();
        });
    }
}
