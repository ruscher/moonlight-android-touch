package com.limelight.brp.players;

import android.Manifest;
import android.annotation.TargetApi;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

/** The invitation someone sent: pasted, scanned or opened as a link. */
@TargetApi(26)
final class UseInvitePage extends Page implements Players.Redeemed {
    private final EditText field;
    private final Button go, scan;
    private final TextView told, digits;
    private final LinearLayout column;
    private ScanView scanner;
    private boolean asking;

    UseInvitePage(PlayersView players, String link) {
        super(players);
        column = scrolling();
        column.addView(Look.body(context, R.string.players_use_invite_text));
        field = Look.field(context, R.string.players_invitation, 8192);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        field.setOnEditorActionListener((view, action, event) -> {
            use();
            return true;
        });
        field.setText(link);
        column.addView(field, Look.above(context, 12));
        go = Look.main(context, R.string.players_continue, view -> use());
        column.addView(go, Look.above(context, 12));
        scan = Look.plain(context, R.string.players_scan, view -> scan());
        column.addView(scan, Look.above(context, 8));
        told = Look.text(context, "", 16, R.color.brp_text);
        told.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(told, Look.above(context, 16));
        digits = ListPage.digits(context, "");
        digits.setVisibility(View.GONE);
        column.addView(digits, Look.above(context, 8));
    }

    @Override
    CharSequence title() {
        return context.getString(R.string.players_use_invite);
    }

    String link() {
        return field.getText().toString();
    }

    private void use() {
        String link = field.getText().toString().trim();
        if (link.isEmpty() || asking) {
            return;
        }
        players.hideKeyboard();
        asking = true;
        go.setEnabled(false);
        scan.setEnabled(false);
        told.setText(R.string.players_connecting);
        hub.players().acceptInvite(link, this);
    }

    private void scan() {
        if (scanner != null) {
            stopScanning();
            return;
        }
        hub.withCamera(granted -> {
            if (!granted) {
                told.setText(R.string.players_camera_denied);
                return;
            }
            scan.setText(R.string.players_stop_scanning);
            scanner = new ScanView(context, link -> {
                stopScanning();
                if (link == null) {
                    told.setText(R.string.players_camera_failed);
                    return;
                }
                field.setText(link);
                use();
            });
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(Look.dp(context, 280), Look.dp(context, 280));
            place.gravity = Gravity.CENTER_HORIZONTAL;
            place.topMargin = Look.dp(context, 12);
            column.addView(scanner, column.indexOfChild(scan), place);
        });
    }

    private void stopScanning() {
        if (scanner != null) {
            column.removeView(scanner);
            scanner = null;
            scan.setText(R.string.players_scan);
        }
    }

    @Override
    public void waiting(String name, String code) {
        told.setText(context.getString(R.string.players_must_accept, name));
        digits.setText(code);
        digits.setContentDescription(ListPage.spoken(code));
        digits.setVisibility(View.VISIBLE);
    }

    @Override
    public void done(String device, String reason) {
        asking = false;
        go.setEnabled(true);
        scan.setEnabled(true);
        digits.setVisibility(View.GONE);
        if (reason.isEmpty()) {
            told.setText("");
            players.openAlone(new ConversationPage(players, device));
        } else {
            told.setText(PlayersWords.pairProblem(reason));
        }
    }

    @Override
    void lostFocus() {
        stopScanning();
    }

    @Override
    void left() {
        stopScanning();
        if (asking && hub.players() != null) {
            hub.players().cancelInvite();
        }
    }
}
