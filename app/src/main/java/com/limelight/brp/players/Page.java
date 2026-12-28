package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** One page of {@link PlayersView}. It lives from being opened until Back. */
@TargetApi(26)
abstract class Page {
    final PlayersView players;
    final PlayersHub hub;
    final Context context;
    View view;

    Page(PlayersView players) {
        this.players = players;
        this.hub = players.hub;
        this.context = players.context();
    }

    /** A page that scrolls, at most as wide as is comfortable to read. */
    LinearLayout scrolling() {
        LinearLayout column = Look.column(context);
        int side = Look.dp(context, 16);
        column.setPadding(side, Look.dp(context, 8), side, Look.dp(context, 24));
        ScrollView scroll = new ScrollView(context) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int spare = MeasureSpec.getSize(widthSpec) - Look.dp(getContext(), 560);
                setPadding(Math.max(0, spare / 2), 0, Math.max(0, spare / 2), 0);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.addView(column, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        view = scroll;
        return column;
    }

    abstract CharSequence title();

    CharSequence subtitle() {
        return "";
    }

    /** The conversation this page shows, "" for none. */
    String conversation() {
        return "";
    }

    void addActions(LinearLayout actions) {
    }

    /** True when Back was used inside the page. */
    boolean back() {
        return false;
    }

    /** Whether it wants the whole view for a picture. */
    boolean fills() {
        return false;
    }

    /** The page is shown, or the people and conversations changed. */
    void changed() {
    }

    void left() {
    }

    void lostFocus() {
    }

    void conversationChanged(String conversation) {
    }

    void callChanged(CallView before) {
    }

    void speakingChanged() {
    }

    void pictureChanged(String device, String kind) {
    }
}
