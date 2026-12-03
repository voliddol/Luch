package com.local.tvlauncher;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;

/** A settings sub-screen. Back returns to the selected idle setting. */
public final class IdlePreviewActivity extends Activity {
    private IdleScreen screen;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Prefs prefs = new Prefs(this);
        Ui.apply(prefs.theme());
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        screen = new IdleScreen(this, prefs, new ProjectorBeam(prefs));
        setContentView(screen);
    }

    @Override protected void onResume() {
        super.onResume();
        screen.start(() -> Toast.makeText(this, "Нет доступных фотографий. Проверьте папку и подключение накопителя.",
                Toast.LENGTH_LONG).show());
    }

    @Override protected void onPause() {
        screen.stop();
        super.onPause();
    }
}
