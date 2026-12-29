package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

/**
 * Asks Android's own questions (microphone, camera, screen, notifications) without a
 * picture of its own. The stream stays visible behind it, so asking does not end a game.
 */
@TargetApi(26)
public final class PlayersConsentActivity extends Activity {
    static final String PERMISSION = "permission";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            return; // the question is still on screen
        }
        String permission = getIntent().getStringExtra(PERMISSION);
        if (permission != null) {
            requestPermissions(new String[]{permission}, 1);
        } else {
            startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        answer(results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED, null);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        answer(result == RESULT_OK && data != null, data);
    }

    private void answer(boolean granted, Intent screen) {
        finish();
        overridePendingTransition(0, 0);
        PlayersHub.get(this).consented(granted, screen);
    }
}
