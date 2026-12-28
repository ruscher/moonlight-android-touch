package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import com.limelight.R;

/**
 * The views the Players screens are made of. Colors come from the context, so the same
 * screens follow the phone's light or dark theme, and are always dark over a game.
 */
@TargetApi(26)
final class Look {
    private Look() {
    }

    static int dp(Context c, float dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, c.getResources().getDisplayMetrics()));
    }

    static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams small() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** Takes what the others leave. */
    static LinearLayout.LayoutParams rest() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    static LinearLayout.LayoutParams above(Context c, int dp) {
        LinearLayout.LayoutParams params = wide();
        params.topMargin = dp(c, dp);
        return params;
    }

    static LinearLayout column(Context c) {
        LinearLayout column = new LinearLayout(c);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static LinearLayout line(Context c) {
        LinearLayout line = new LinearLayout(c);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setBaselineAligned(false);
        return line;
    }

    static TextView text(Context c, CharSequence words, float sp, int color) {
        TextView text = new TextView(c);
        text.setText(words);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        text.setTextColor(c.getColor(color));
        text.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        return text;
    }

    static TextView body(Context c, int words) {
        return text(c, c.getString(words), 15, R.color.brp_text);
    }

    static TextView quiet(Context c, CharSequence words) {
        return text(c, words, 14, R.color.brp_text_secondary);
    }

    static TextView heading(Context c, int words) {
        TextView heading = text(c, c.getString(words), 14, R.color.brp_accent_text);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setPadding(0, dp(c, 20), 0, dp(c, 6));
        headingFor(heading);
        return heading;
    }

    static void headingFor(TextView text) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            text.setAccessibilityHeading(true);
        }
    }

    static TextView oneLine(TextView text) {
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        return text;
    }

    private static GradientDrawable shape(int color, float radius, int stroke, int strokeColor) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        if (stroke > 0) {
            shape.setStroke(stroke, strokeColor);
        }
        return shape;
    }

    /** A filled shape that shows focus with a ring and a press with a ripple. */
    static Drawable filled(Context c, int color, float radiusDp) {
        float radius = dp(c, radiusDp);
        int fill = c.getColor(color);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, shape(fill, radius, dp(c, 3), c.getColor(R.color.brp_focus)));
        states.addState(new int[]{}, shape(fill, radius, 0, 0));
        return new RippleDrawable(ColorStateList.valueOf(c.getColor(R.color.brp_ripple)), states, shape(0xFFFFFFFF, radius, 0, 0));
    }

    static Drawable card(Context c) {
        return shape(c.getColor(R.color.brp_surface), dp(c, 16), dp(c, 1), c.getColor(R.color.brp_outline));
    }

    static Drawable ring(Context c, boolean on) {
        return shape(c.getColor(R.color.brp_surface), dp(c, 14), dp(c, on ? 3 : 1), c.getColor(on ? R.color.brp_status_online : R.color.brp_outline));
    }

    private static Button button(Context c, CharSequence words, Drawable background, int color, View.OnClickListener click) {
        Button button = new Button(c, null, 0);
        button.setText(words);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(c.getColor(color));
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(c, 48));
        button.setMinimumHeight(dp(c, 48));
        button.setMinWidth(dp(c, 64));
        button.setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8));
        button.setBackground(background);
        button.setFocusable(true);
        button.setClickable(true);
        button.setOnClickListener(click);
        return button;
    }

    static Button main(Context c, int words, View.OnClickListener click) {
        return button(c, c.getString(words), c.getDrawable(R.drawable.brp_button_primary), R.color.brp_on_primary, click);
    }

    static Button plain(Context c, int words, View.OnClickListener click) {
        return button(c, c.getString(words), c.getDrawable(R.drawable.brp_button_secondary), R.color.brp_text, click);
    }

    static Button danger(Context c, int words, View.OnClickListener click) {
        return button(c, c.getString(words), filled(c, R.color.brp_danger, 12), R.color.brp_on_primary, click);
    }

    /** Asks once more on the button itself: a dialog would take the keyboard from a game. */
    static Button confirmed(Context c, int words, int again, Runnable work) {
        Button button = plain(c, words, null);
        Runnable calm = () -> {
            button.setTag(null);
            button.setText(words);
        };
        button.setOnClickListener(view -> {
            button.removeCallbacks(calm);
            if (button.getTag() != null) {
                calm.run();
                work.run();
                return;
            }
            button.setTag(again);
            button.setText(again);
            button.announceForAccessibility(c.getString(again));
            button.postDelayed(calm, 5000);
        });
        return button;
    }

    /** The icon with its word under it, large enough to hit during a game. */
    static Button action(Context c, int icon, int words, boolean danger, View.OnClickListener click) {
        Button button = danger ? danger(c, words, click) : button(c, c.getString(words), filled(c, R.color.brp_surface_elevated, 14), R.color.brp_text, click);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        button.setMinWidth(dp(c, 88));
        button.setMinimumWidth(dp(c, 88));
        button.setMaxWidth(dp(c, 140));
        button.setPadding(dp(c, 8), dp(c, 10), dp(c, 8), dp(c, 8));
        say(button, icon, words);
        return button;
    }

    static void say(Button button, int icon, int words) {
        Drawable image = button.getContext().getDrawable(icon).mutate();
        image.setTint(button.getCurrentTextColor());
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, image, null, null);
        button.setCompoundDrawablePadding(dp(button.getContext(), 4));
        button.setText(words);
    }

    static ImageButton icon(Context c, int icon, int words, View.OnClickListener click) {
        ImageButton button = new ImageButton(c, null, 0);
        button.setBackground(c.getDrawable(R.drawable.brp_icon_button));
        button.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
        button.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        button.setImageTintList(ColorStateList.valueOf(c.getColor(R.color.brp_text)));
        button.setFocusable(true);
        button.setClickable(true);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 48), dp(c, 48)));
        button.setOnClickListener(click);
        picture(button, icon, words);
        return button;
    }

    static void picture(ImageButton button, int icon, int words) {
        button.setImageResource(icon);
        String name = button.getContext().getString(words);
        button.setContentDescription(name);
        button.setTooltipText(name);
    }

    static Switch toggle(Context c, int words, boolean on, android.widget.CompoundButton.OnCheckedChangeListener changed) {
        Switch toggle = new Switch(c);
        toggle.setText(words);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        toggle.setTextColor(c.getColor(R.color.brp_text));
        toggle.setMinHeight(dp(c, 48));
        toggle.setChecked(on);
        toggle.setOnCheckedChangeListener(changed);
        return toggle;
    }

    static EditText field(Context c, int hint, int limit) {
        EditText field = new EditText(c, null, 0);
        field.setHint(hint);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        field.setTextColor(c.getColor(R.color.brp_text));
        field.setHintTextColor(c.getColor(R.color.brp_text_secondary));
        field.setBackground(filled(c, R.color.brp_surface_elevated, 14));
        field.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        field.setFocusableInTouchMode(true);
        field.setCursorVisible(true);
        field.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        field.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        field.setMinHeight(dp(c, 48));
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        return field;
    }
}
