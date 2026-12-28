package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import com.limelight.R;
import com.limelight.utils.UiHelper;

/** Players in a screen of its own; also where notifications and invitation links arrive. */
@TargetApi(26)
public final class PlayersActivity extends Activity implements PlayersView.Host {
    static final String CONVERSATION = "conversation", ACTION_CALL = "io.github.bigremoteplay.CALL", ACTION_ANSWER = "io.github.bigremoteplay.ANSWER";

    private PlayersView view;
    private FrameLayout root;
    private OnBackInvokedCallback back;
    private Configuration shownWith;
    private boolean full;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiHelper.setLocale(this);
        shownWith = new Configuration(getResources().getConfiguration());
        root = new FrameLayout(this);
        setContentView(root);
        UiHelper.notifyNewRootView(this);
        if (!PlayersHub.supported()) {
            android.widget.TextView old = new android.widget.TextView(this);
            old.setText(R.string.players_old_android);
            old.setTextSize(18);
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            old.setPadding(pad, pad, pad, pad);
            root.addView(old);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            back = () -> view.back();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
        show();
        if (state == null) {
            handle(getIntent());
        }
    }

    private void show() {
        root.removeAllViews();
        view = new PlayersView(this, this);
        root.addView(view);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (view != null) {
            handle(intent);
        }
    }

    private void handle(Intent intent) {
        Uri link = intent.getData();
        if (link != null && link.toString().startsWith(Protocol.Invite.PREFIX)) {
            // Only filled in: the person sees whose name it has and confirms with the digits.
            view.showInvitation(link.toString());
            return;
        }
        if (intent.getComponent() == null || !PlayersActivity.class.getName().equals(intent.getComponent().getClassName())) {
            return; // through the link anyone can open, which carries an invitation and nothing else
        }
        String conversation = intent.getStringExtra(CONVERSATION);
        if (conversation != null && !conversation.isEmpty()) {
            view.showConversation(conversation);
        }
        if (ACTION_ANSWER.equals(intent.getAction())) {
            intent.setAction(ACTION_CALL); // answered once
            if (PlayersHub.get(this).call().state == CallView.State.RINGING) {
                view.answer();
            }
        }
        if (ACTION_CALL.equals(intent.getAction())) {
            view.showCall();
        }
    }

    /** Colors, text sizes and direction come from the new configuration. The call and the messages belong to the hub. */
    @Override
    public void onConfigurationChanged(Configuration now) {
        super.onConfigurationChanged(now);
        int changed = shownWith.diff(now);
        shownWith = new Configuration(now);
        if (view != null && (changed & (ActivityInfo.CONFIG_UI_MODE | ActivityInfo.CONFIG_FONT_SCALE | ActivityInfo.CONFIG_LAYOUT_DIRECTION)) != 0) {
            String conversation = view.conversation();
            show();
            view.showConversation(conversation);
        }
    }

    @Override
    public void onBackPressed() {
        if (view == null) {
            super.onBackPressed();
        } else {
            view.back();
        }
    }

    // PlayersView.Host

    @Override
    public Activity activity() {
        return this;
    }

    @Override
    public void close() {
        finish();
    }

    @Override
    public void fill(boolean all) {
        if (all == full || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        full = all;
        getWindow().getDecorView().setBackgroundColor(all ? 0xFF000000 : getColor(R.color.brp_window));
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (all) {
                bars.hide(WindowInsets.Type.systemBars());
            } else {
                bars.show(WindowInsets.Type.systemBars());
            }
        }
    }

    @Override
    public boolean overGame() {
        return false;
    }
}
