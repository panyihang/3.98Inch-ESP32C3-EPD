package com.epd.calendar;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

final class EpdViews {
    static final int PAPER = 0xfff5f1e8;
    static final int CARD = 0xfffffdf8;
    static final int INK = 0xff28251f;
    static final int MUTED = 0xff635d53;
    static final int BORDER = 0xffdfd8c9;
    static final int RED = 0xffa13b29;
    static final int RED_LIGHT = 0xfff7e5dc;
    static final int GREEN = 0xff385644;
    static final int GREEN_LIGHT = 0xffe4ede1;
    static final int SOFT = 0xffeee8da;
    private final Context context;

    EpdViews(Context context) { this.context = context; }

    int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    GradientDrawable shape(int fill, int stroke, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) background.setStroke(dp(1), stroke);
        return background;
    }

    LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(context);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    TextView text(String value, int size, int color, boolean bold) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        label.setLineSpacing(dp(2), 1);
        return label;
    }

    void gap(LinearLayout container, int height) {
        if (container.getOrientation() == LinearLayout.VERTICAL) {
            container.addView(new View(context), -1, dp(height));
        } else {
            container.addView(new View(context), dp(height), 1);
        }
    }

    LinearLayout card(LinearLayout parent, String title) {
        LinearLayout card = vertical();
        card.setBackground(shape(CARD, BORDER, 20));
        int pad = dp(16);
        card.setPadding(pad, pad, pad, pad);
        parent.addView(card, -1, -2);
        if (title != null) {
            card.addView(text(title, 18, INK, true));
            gap(card, 10);
        }
        return card;
    }

    TextView button(String value, boolean primary, boolean selected, boolean enabled, Runnable action) {
        int background = primary ? RED : selected ? RED_LIGHT : CARD;
        int border = primary || selected ? Color.TRANSPARENT : BORDER;
        TextView button = text(value, 14, primary ? Color.WHITE : selected ? RED : INK, true);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x21000000),
                shape(background, border, 11), null));
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setPadding(dp(7), dp(7), dp(7), dp(7));
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1 : 0.48f);
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
                info.setSelected(selected);
            }
        });
        if (enabled) button.setOnClickListener(view -> action.run());
        return button;
    }

    void equal(LinearLayout row, View child) {
        row.addView(child, new LinearLayout.LayoutParams(0, -2, 1));
    }

    EditText field(String hint, String value, int inputType) {
        EditText field = new EditText(context);
        field.setTextSize(15);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setInputType(inputType);
        field.setSingleLine(true);
        field.setText(value);
        field.setSelectAllOnFocus(false);
        field.setMinHeight(dp(50));
        field.setPadding(dp(12), dp(6), dp(12), dp(6));
        field.setBackground(shape(PAPER, BORDER, 10));
        if ((inputType & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        return field;
    }

    void details(LinearLayout card, String left, String right) {
        LinearLayout line = row();
        line.setMinimumHeight(dp(33));
        TextView name = text(left, 14, MUTED, false);
        line.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = text(right, 14, INK, true);
        value.setGravity(Gravity.END);
        line.addView(value);
        card.addView(line, -1, -2);
    }

    TextView pill(String value, boolean connected) {
        TextView view = text(value, 12, connected ? GREEN : MUTED, true);
        view.setPadding(dp(11), dp(6), dp(11), dp(6));
        view.setBackground(shape(connected ? GREEN_LIGHT : SOFT, Color.TRANSPARENT, 20));
        return view;
    }
}
