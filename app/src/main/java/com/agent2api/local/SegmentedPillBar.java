package com.agent2api.local;

import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 自适应分段胶囊条：任意屏幕/大字号都不溢出。
 *
 * <p>先按「自然宽度」量一遍：总宽装得下就用 WRAP_CONTENT（保持饱满观感）；
 * 装不下就切成 weight=1 等分并给文字加 END 省略。窗口尺寸变化（旋转/分屏/
 * 折叠展开）会重新判定。每项都有最小高度 40dp 的触控区。
 */
public final class SegmentedPillBar extends LinearLayout {

    public interface OnPick {
        void onPick(String value);
    }

    private final Activity host;
    private final Ui ui;
    private final List<TextView> items = new ArrayList<>();
    private final List<String> values = new ArrayList<>();
    private String selected;
    private OnPick pick;
    /** 0=natural(WRAP)，1=equal(weight)；-1 未定。 */
    private int lastMode = -1;
    private int lastWidth = -1;

    public SegmentedPillBar(Activity host, Ui ui) {
        super(host);
        this.host = host;
        this.ui = ui;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setMinimumHeight(ui.dp(40));
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0 && w != lastWidth) {
                lastWidth = w;
                applyAdaptive(w - getPaddingLeft() - getPaddingRight());
            }
        });
    }

    /** 加一项：value 业务值不可改，label 显示文字，iconRes=0 表示无图标。 */
    public void addItem(String value, String label, int iconRes) {
        TextView t = ui.text(label, 12.5f, M3.ON_SURFACE_VARIANT, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setMaxLines(1);
        t.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6));
        if (iconRes != 0) {
            Drawable d = host.getDrawable(iconRes);
            if (d != null) {
                int sz = ui.dp(16);
                d.setBounds(0, 0, sz, sz);
                t.setCompoundDrawables(d, null, null, null);
                t.setCompoundDrawablePadding(ui.dp(5));
            }
        }
        t.setOnClickListener(v -> {
            if (!value.equals(selected) && pick != null) {
                setSelected(value);
                pick.onPick(value);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = ui.dp(8);
        addView(t, lp);
        items.add(t);
        values.add(value);
        refreshStyles();
        lastMode = -1; // 项变了重新判定
        lastWidth = -1;
    }

    public void setSelected(String value) {
        selected = value;
        refreshStyles();
    }

    public void setOnPick(OnPick l) {
        this.pick = l;
    }

    private void refreshStyles() {
        for (int i = 0; i < items.size(); i++) {
            TextView t = items.get(i);
            boolean on = values.get(i).equals(selected);
            t.setTextColor(on ? ui.col(M3.ON_PRIMARY) : ui.col(M3.ON_SURFACE_VARIANT));
            Drawable d = t.getCompoundDrawables()[0];
            if (d != null) {
                d.setColorFilter(on ? ui.col(M3.ON_PRIMARY) : ui.col(M3.ON_SURFACE_VARIANT),
                        android.graphics.PorterDuff.Mode.SRC_IN);
            }
            t.setBackground(on
                    ? ui.round(ui.col(M3.PRIMARY), 999)
                    : ui.roundStroke(android.graphics.Color.TRANSPARENT, 999,
                    ui.col(M3.OUTLINE_VARIANT), 1f));
        }
    }

    /** 量自然总宽，装得下就 WRAP，装不下就等分+省略。 */
    private void applyAdaptive(int available) {
        if (items.isEmpty() || available <= 0) {
            return;
        }
        int total = 0;
        for (TextView t : items) {
            ViewGroup.LayoutParams lp = t.getLayoutParams();
            int margin = (lp instanceof LinearLayout.LayoutParams)
                    ? ((LinearLayout.LayoutParams) lp).rightMargin : 0;
            t.measure(android.view.View.MeasureSpec.makeMeasureSpec(0,
                            android.view.View.MeasureSpec.UNSPECIFIED),
                    android.view.View.MeasureSpec.makeMeasureSpec(0,
                            android.view.View.MeasureSpec.UNSPECIFIED));
            total += t.getMeasuredWidth() + margin;
        }
        int mode = total <= available ? 0 : 1;
        if (mode == lastMode) {
            return;
        }
        lastMode = mode;
        for (TextView t : items) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) t.getLayoutParams();
            if (mode == 0) {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.weight = 0f;
                t.setEllipsize(null);
            } else {
                lp.width = 0;
                lp.weight = 1f;
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            }
            t.setLayoutParams(lp);
        }
        requestLayout();
    }
}
