package app.actionhub;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

final class HubUi {
    static final int BG = 0xff0b101a, SURFACE = 0xff161f2e, LINE = 0xff293547;
    static final int INK = 0xfff3f6fa, MUTED = 0xffa5b3c8, AMBER = 0xffffb657;
    static final int MINT = 0xff54e0b3, RED = 0xffff8f8b, BLUE = 0xff83bbff;
    final Context context;
    final boolean narrow;
    final int gutter;

    HubUi(Context context) {
        this.context = context;
        var config = context.getResources().getConfiguration();
        narrow = config.screenWidthDp / config.fontScale < 340;
        gutter = config.screenWidthDp < 360 ? 14 : 20;
    }

    int dp(int n) {
        return Math.round(n * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout v = new LinearLayout(context);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    LinearLayout row() {
        LinearLayout v = new LinearLayout(context);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    void pad(View view, int x, int y) {
        view.setPadding(dp(x), dp(y), dp(x), dp(y));
    }

    void add(LinearLayout parent, View child, int gap) {
        var p = new LinearLayout.LayoutParams(
                parent.getOrientation() == LinearLayout.VERTICAL ? MATCH_PARENT : WRAP_CONTENT,
                WRAP_CONTENT);
        if (parent.getOrientation() == LinearLayout.VERTICAL) p.topMargin = dp(gap);
        else p.leftMargin = dp(gap);
        parent.addView(child, p);
    }

    void flex(LinearLayout parent, View child) {
        boolean row = parent.getOrientation() == LinearLayout.HORIZONTAL;
        parent.addView(child, new LinearLayout.LayoutParams(
                row ? 0 : MATCH_PARENT, row ? WRAP_CONTENT : 0, 1));
    }

    void divider(LinearLayout parent, int gap) {
        View line = new View(context);
        line.setBackgroundColor(LINE);
        var params = new LinearLayout.LayoutParams(MATCH_PARENT, dp(1));
        params.topMargin = dp(gap);
        parent.addView(line, params);
    }

    TextView text(String value, int size, int color, boolean medium) {
        TextView v = new TextView(context);
        v.setTextColor(color);
        v.setTextSize(size);
        if (medium) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setText(value);
        return v;
    }

    TextView heading(String value, int size) {
        TextView title = text(value, size, INK, true);
        title.setAccessibilityHeading(true);
        title.setLetterSpacing(-0.018f);
        return title;
    }

    Drawable icon(int id, int size, int color) {
        Drawable d = context.getDrawable(id).mutate();
        d.setBounds(0, 0, dp(size), dp(size));
        d.setTint(color);
        return d;
    }

    void leading(TextView tv, int id, int size, int color) {
        tv.setCompoundDrawables(icon(id, size, color), null, null, null);
        tv.setCompoundDrawablePadding(dp(7));
    }

    GradientDrawable shape(int color, int radius, int border) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        if (border != 0) d.setStroke(dp(1), border);
        return d;
    }

    void ripple(View v, int color, int radius) {
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x28ffffff),
                shape(color, radius, 0), shape(INK, radius, 0)));
        v.setMinimumHeight(dp(48));
        v.setFocusable(true);
    }

    Button button(String title, int fill, int color, View.OnClickListener action) {
        Button b = new Button(context);
        b.setStateListAnimator(null);
        b.setAllCaps(false);
        b.setLetterSpacing(0);
        b.setText(title);
        b.setTextSize(15);
        b.setTextColor(color);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        ripple(b, fill, 14);
        pad(b, 10, 7);
        b.setOnClickListener(action);
        return b;
    }

    static int tint(int color) { return (color & 0xffffff) | 0x20_000000; }

    TextView badge(String kind) {
        int color = switch (kind) {
            case "approval" -> RED;
            case "manual" -> AMBER;
            case "decision" -> 0xffc4a8ff;
            case "info" -> BLUE;
            default -> MINT;
        };
        TextView badge = text(kind, 13, color, true);
        pad(badge, 9, 3);
        badge.setBackground(shape(tint(color), 8, 0));
        return badge;
    }

    /** The pulse is decorative. Only the adjacent label communicates connection state. */
    static final class Signal extends View {
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path wave = new Path();
        private int color;
        private Shader glow;

        Signal(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            brush.setStrokeCap(Paint.Cap.ROUND);
            brush.setStrokeJoin(Paint.Join.ROUND);
            wave.moveTo(-47, 0);
            wave.lineTo(-22, 0);
            wave.lineTo(-16, -8);
            wave.lineTo(-9, 12);
            wave.lineTo(0, -21);
            wave.lineTo(9, 19);
            wave.lineTo(17, -7);
            wave.lineTo(22, 0);
            wave.lineTo(45, 0);
        }

        void setColor(int value) {
            if (value == color) return;
            color = value;
            glow = new RadialGradient(0, 0, 52, tint(color), 0, Shader.TileMode.CLAMP);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            c.translate(getWidth() / 2f, getHeight() / 2f);
            float scale = getWidth() / 100f;
            c.scale(scale, scale);
            brush.setShader(glow);
            brush.setStyle(Paint.Style.FILL);
            c.drawCircle(0, 0, 52, brush);
            brush.setShader(null);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(1);
            brush.setColor(color);
            for (int i = 1; i <= 3; i++) {
                brush.setAlpha(85 - 19 * i);
                c.drawCircle(0, 0, 11 + 11 * i, brush);
            }
            brush.setAlpha(255);
            brush.setStrokeWidth(2.6f);
            c.drawPath(wave, brush);
            brush.setStyle(Paint.Style.FILL);
            c.drawCircle(45, 0, 3, brush);
        }
    }
}
