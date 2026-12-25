package io.github.realfakegitter.notifolders;

import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;

/** Keeps content clear of the status bar, navigation bar, cutout and keyboard (edge-to-edge). */
final class Edge {
    private Edge() {}

    static void apply(final View v, final int l, final int t, final int r, final int b) {
        final float d = v.getResources().getDisplayMetrics().density;
        final int bl = (int) (l * d + 0.5f);
        final int bt = (int) (t * d + 0.5f);
        final int br = (int) (r * d + 0.5f);
        final int bb = (int) (b * d + 0.5f);
        v.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                int sl = 0, st = 0, sr = 0, sb = 0;
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets gi = insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                    sl = gi.left; st = gi.top; sr = gi.right; sb = gi.bottom;
                } else {
                    sl = insets.getSystemWindowInsetLeft();
                    st = insets.getSystemWindowInsetTop();
                    sr = insets.getSystemWindowInsetRight();
                    sb = insets.getSystemWindowInsetBottom();
                }
                view.setPadding(bl + sl, bt + st, br + sr, bb + sb);
                return insets;
            }
        });
    }

    static int dp(View v, int value) {
        return (int) (value * v.getResources().getDisplayMetrics().density + 0.5f);
    }
}
