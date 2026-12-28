package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Build;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.limelight.R;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** An invitation for one person, to scan or to send. */
@TargetApi(26)
final class InvitePage extends Page {
    private final LinearLayout column;
    private final Set<String> before = new HashSet<>();
    private Protocol.Invite invite;

    InvitePage(PlayersView players) {
        super(players);
        column = scrolling();
        column.addView(Look.body(context, R.string.players_invite_text));
        for (Overview.PlayerView view : hub.overview().players()) {
            before.add(view.player().id());
        }
        hub.invite(this::made);
    }

    @Override
    CharSequence title() {
        return context.getString(R.string.players_invite);
    }

    private void made(Protocol.Invite made) {
        if (made == null) {
            column.addView(Look.body(context, R.string.players_no_network), Look.above(context, 16));
            return;
        }
        invite = made;
        String link = made.toUri();
        ImageView code = new ImageView(context);
        BitmapDrawable squares = new BitmapDrawable(context.getResources(), qr(link));
        squares.setFilterBitmap(false);
        code.setImageDrawable(squares);
        code.setContentDescription(context.getString(R.string.players_qr));
        int side = Math.min(Look.dp(context, 280), context.getResources().getDisplayMetrics().widthPixels - Look.dp(context, 48));
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(side, side);
        place.gravity = Gravity.CENTER_HORIZONTAL;
        place.topMargin = Look.dp(context, 16);
        column.addView(code, place);
        column.addView(Look.main(context, R.string.players_send_invite, view -> share(link)), Look.above(context, 16));
        Button copy = Look.plain(context, R.string.players_copy_invite, null);
        copy.setOnClickListener(view -> {
            copy(link);
            copy.setText(R.string.players_copied);
        });
        column.addView(copy, Look.above(context, 8));
        column.addView(Look.quiet(context, context.getString(R.string.players_invite_note)), Look.above(context, 16));
        column.addView(Look.plain(context, R.string.players_cancel_invite, view -> {
            hub.revoke(made.id());
            players.leave(this);
        }), Look.above(context, 16));
    }

    private void share(String link) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link);
        players.host.activity().startActivity(Intent.createChooser(send, context.getString(R.string.players_send_invite)));
    }

    private void copy(String link) {
        ClipData clip = ClipData.newPlainText(context.getString(R.string.players_invitation), link);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Whoever has the link can use it once: Android does not show it.
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        context.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
    }

    /** One pixel for each square, with the quiet zone; always dark on white, whatever the theme. */
    private static Bitmap qr(String link) {
        BitMatrix squares;
        try {
            squares = new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 1, 1, Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.L));
        } catch (WriterException e) {
            throw new IllegalStateException(e); // an invitation is far shorter than what a QR code holds
        }
        int[] pixels = new int[squares.getWidth() * squares.getHeight()];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = squares.get(i % squares.getWidth(), i / squares.getWidth()) ? 0xFF000000 : 0xFFFFFFFF;
        }
        return Bitmap.createBitmap(pixels, squares.getWidth(), squares.getHeight(), Bitmap.Config.ARGB_8888);
    }

    /** Whoever used it is asked about on the list; the page is done when they came in. */
    @Override
    void changed() {
        if (!hub.requests().isEmpty()) {
            players.post(() -> players.leave(this));
            return;
        }
        for (Overview.PlayerView view : hub.overview().players()) {
            if (invite != null && !before.contains(view.player().id())) {
                players.post(() -> players.showConversation(view.player().id()));
                return;
            }
        }
    }
}
