package app.fbglass.extension;

import android.app.Activity;
import android.app.Application;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Liquid glass tab bar for Facebook, the same look and behaviour as in Lucent / Iris.
 *
 * Facebook's main screen (FbMainTabActivity) hands itself over from its onCreate. Once the screen
 * shows, the row of tabs (TabBarContainerLayout, a class Facebook keeps) is looked up, a picture
 * of each tab's icon is taken, Facebook's bar is made invisible and a floating glass bar is put
 * over the bottom of the window in its place. Taps on the glass bar go on to Facebook's own tab
 * buttons, so everything Facebook does on a tab tap (switching, scrolling to the top, the account
 * switcher on a long press) keeps working. The icons are taken again when the selected tab
 * changes (Facebook draws the selected tab's icon filled) and every few seconds (badges).
 * If anything goes wrong, Facebook's own bar comes back.
 *
 * Made to run beside Hushfacebook: it only reads Facebook's views and sets the bar's alpha, which
 * Hushfacebook doesn't touch. Hushfacebook's Rounded tab bar should be off.
 */
public final class FbGlass implements ViewTreeObserver.OnPreDrawListener {
    private static final String TAG = "FbGlass";
    static final String MAIN_SCREEN = "com.facebook.katana.activity.FbMainTabActivity";
    static final String TAB_ROW = "com.facebook.navigation.tabbar.ui.TabBarContainerLayout";
    private static final WeakHashMap<Activity, FbGlass> INSTANCES = new WeakHashMap<>();

    /**
     * Entry point, injected at the start of the main screen's onCreate (which may be declared in a
     * superclass that other screens share, so the screen is checked). No view is touched here:
     * the window isn't set up yet. The glass starts once the screen has resumed.
     */
    public static void onCreate(Activity activity) {
        try {
            if (activity == null || !MAIN_SCREEN.equals(activity.getClass().getName())) return;
            if (INSTANCES.containsKey(activity)) return;
            CrashLog.install(activity);
            FbGlass g = new FbGlass(activity);
            INSTANCES.put(activity, g);
            if (Build.VERSION.SDK_INT >= 29) {
                activity.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                    @Override public void onActivityPostResumed(Activity a) { g.startOnce(); }
                    @Override public void onActivityCreated(Activity a, Bundle b) { }
                    @Override public void onActivityStarted(Activity a) { }
                    @Override public void onActivityResumed(Activity a) { }
                    @Override public void onActivityPaused(Activity a) { }
                    @Override public void onActivityStopped(Activity a) { }
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
                    @Override public void onActivityDestroyed(Activity a) { }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
        }
    }

    private final Activity act;
    private final float d;
    private boolean started = false;
    private FrameLayout decor;
    private View content;

    // Facebook's own bar
    private View row;        // TabBarContainerLayout, the row of tabs
    private View bar;        // the whole bar around it (what is made invisible)
    private float barAlpha = 1f;
    private final List<View> fbTabs = new ArrayList<>();
    private boolean installed = false;
    private boolean failed = false;
    private int lookFrames = 0;
    private int lostFrames = 0;
    private int giveUpFrames = 0;

    // our glass bar
    private FrameLayout dock;
    private FrameLayout glassBar;
    private View capsule;
    private LinearLayout items;
    private final List<View> itemViews = new ArrayList<>();
    /** Each tab's icon as Facebook draws it unselected (outline) and selected (filled). */
    private final List<ImageView> icons = new ArrayList<>();
    private final List<ImageView> iconsOn = new ArrayList<>();
    private final List<Bitmap> offBmp = new ArrayList<>();
    private final List<Bitmap> onBmp = new ArrayList<>();
    private final List<ImageView> badges = new ArrayList<>();
    private final List<ImageView> halos = new ArrayList<>();
    private final List<Boolean> tinted = new ArrayList<>();
    private HoleDrawable barBg;
    private GradientDrawable capFrost;
    private GlassSkin capGlass;
    private LensEffect lens;
    private boolean night = true;
    private int selected = 0;
    private GhostIcons ghostIcons;
    private final int[] cutTmp = new int[2];
    private int stage = Stage.FULL;
    private long nextRefresh = 0L;

    private FbGlass(Activity a) {
        act = a;
        d = a.getResources().getDisplayMetrics().density;
    }

    private int dp(float v) { return Math.round(v * d); }

    /** Runs [r]; any error turns the glass bar off and brings Facebook's own bar back. */
    private void safe(Runnable r) {
        if (failed) return;
        try {
            r.run();
        } catch (Throwable t) {
            Log.e(TAG, "glass bar failed, restoring Facebook's own bar", t);
            CrashLog.write(act, t);
            restore();
        }
    }

    private void startOnce() {
        if (started) return;
        started = true;
        safe(this::start);
    }

    private void start() {
        stage = Stage.begin(act);
        if (stage >= Stage.OFF) return;
        decor = (FrameLayout) act.getWindow().getDecorView();
        content = decor.findViewById(android.R.id.content);
        if (content == null) return;
        decor.getViewTreeObserver().addOnPreDrawListener(this);
        // 10 s without trouble counts as surviving
        decor.postDelayed(() -> Stage.survived(act), 10000);
    }

    @Override
    public boolean onPreDraw() {
        safe(() -> {
            if (!installed) tryInstall();
            else frame();
        });
        return true;
    }

    // ------------------------------------------------------------------ finding Facebook's bar

    /** The row of tabs: the first TabBarContainerLayout in the window. */
    private static View findRow(View v) {
        if (v.getClass().getName().equals(TAB_ROW)) return v;
        if (!(v instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View f = findRow(g.getChildAt(i));
            if (f != null) return f;
        }
        return null;
    }

    /** The bar around [anchor]: its highest ancestor still bar sized (as Hushfacebook finds it). */
    private static View barOf(View anchor, int windowHeight) {
        View b = anchor;
        ViewParent p = anchor.getParent();
        while (p instanceof View) {
            View up = (View) p;
            if (up.getHeight() * 3 > windowHeight) break;
            b = up;
            p = up.getParent();
        }
        return b;
    }

    /** The tab buttons in [r]: the first level with several children, each at most half as wide as the row. */
    private static List<View> tabsIn(View r) {
        List<View> out = new ArrayList<>();
        View host = r;
        while (host instanceof ViewGroup && ((ViewGroup) host).getChildCount() == 1) host = ((ViewGroup) host).getChildAt(0);
        if (!(host instanceof ViewGroup)) return out;
        ViewGroup g = (ViewGroup) host;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0 && c.getHeight() > 0
                && c.getWidth() * 2 <= r.getWidth()) out.add(c);
        }
        return out;
    }

    private final int[] loc = new int[2];
    private final int[] loc2 = new int[2];

    /** Whether [r] sits in the lower half of the window (the bar at the top stays Facebook's). */
    private boolean atBottom(View r) {
        r.getLocationInWindow(loc);
        return (loc[1] + r.getHeight() / 2) * 2 > decor.getHeight();
    }

    private void tryInstall() {
        if (row == null || !row.isAttachedToWindow()) {
            // the tree is big: look every 15 frames
            if (lookFrames++ % 15 != 0) return;
            row = findRow(decor);
            if (row == null) {
                if (++giveUpFrames > 400) failed = true;  // ~100 s with no tab row: leave Facebook alone
                return;
            }
        }
        if (row.getWidth() == 0 || row.getHeight() == 0 || !row.isShown()) return;
        if (!atBottom(row)) return;
        List<View> tabs = tabsIn(row);
        if (tabs.size() < 3) return;
        fbTabs.clear();
        fbTabs.addAll(tabs);
        bar = barOf(row, decor.getHeight());
        barAlpha = bar.getAlpha() > 0f ? bar.getAlpha() : 1f;
        dump();
        buildGlass();
        fold();
        installed = true;
    }

    /** Makes Facebook's bar invisible. It keeps its size and place, so Facebook's layout is untouched. */
    private void fold() {
        if (bar != null && bar.getAlpha() != 0f) bar.setAlpha(0f);
    }

    private void dump() {
        try {
            SharedPreferences sp = act.getSharedPreferences("fbglass", 0);
            String key = "dumped_" + act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
            if (sp.getBoolean(key, false)) return;
            sp.edit().putBoolean(key, true).apply();
            ViewDump.write(act, decor, "tabs=" + fbTabs.size() + " bar=" + bar.getClass().getName());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ icons

    /** A picture of what a tab draws, without its background, cropped to what is drawn. */
    private Bitmap snapshot(View tab) {
        Bitmap full = Bitmap.createBitmap(tab.getWidth(), tab.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(full);
        if (tab instanceof ViewGroup && ((ViewGroup) tab).getChildCount() > 0) {
            // what the tab holds, without its own background (a press ripple or a highlight),
            // drawn without touching the tab, so nothing is laid out again
            ViewGroup g = (ViewGroup) tab;
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE || ch.getWidth() == 0) continue;
                int save = c.save();
                c.translate(ch.getLeft() - g.getScrollX(), ch.getTop() - g.getScrollY());
                c.concat(ch.getMatrix());
                ch.draw(c);
                c.restoreToCount(save);
            }
        } else {
            Drawable bg = tab.getBackground();
            tab.setBackground(null);
            try {
                tab.draw(c);
            } finally {
                tab.setBackground(bg);
            }
        }
        int w = full.getWidth(), h = full.getHeight();
        int l = w, t = h, r = -1, b = -1;
        int[] px = new int[w * h];
        full.getPixels(px, 0, w, 0, 0, w, h);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            if (Color.alpha(px[y * w + x]) > 24) {
                if (x < l) l = x;
                if (x > r) r = x;
                if (y < t) t = y;
                if (y > b) b = y;
            }
        }
        if (r < l || b < t) return full;
        return Bitmap.createBitmap(full, l, t, r - l + 1, b - t + 1);
    }

    /** A notification badge's red (Facebook's #E41E3F and the like). */
    private static boolean badgeRed(int p) {
        int r = Color.red(p), g = Color.green(p), b = Color.blue(p);
        return r > 170 && r - g > 90 && r - b > 50;
    }

    /**
     * A picture rather than an icon (the profile photo): its opaque pixels vary a lot in
     * brightness. An icon is one colour (white, grey or Facebook's blue) with soft edges.
     */
    private static boolean picture(Bitmap bm) {
        int w = bm.getWidth(), h = bm.getHeight();
        double sum = 0, sq = 0;
        int n = 0;
        for (int y = 0; y < h; y += 2) for (int x = 0; x < w; x += 2) {
            int p = bm.getPixel(x, y);
            if (Color.alpha(p) < 220 || badgeRed(p)) continue;
            double lum = 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p);
            sum += lum;
            sq += lum * lum;
            n++;
        }
        if (n < 20) return false;
        double mean = sum / n;
        return Math.sqrt(Math.max(0, sq / n - mean * mean)) > 32;
    }

    /** [bm] split into the icon (index 0) and the red badge on it (index 1, null when none). */
    private static Bitmap[] split(Bitmap bm) {
        int w = bm.getWidth(), h = bm.getHeight();
        int[] px = new int[w * h];
        bm.getPixels(px, 0, w, 0, 0, w, h);
        int[] badge = null;
        for (int i = 0; i < px.length; i++) {
            if (Color.alpha(px[i]) > 24 && badgeRed(px[i])) {
                if (badge == null) badge = new int[px.length];
                badge[i] = px[i];
                px[i] = 0;
            }
        }
        if (badge == null) return new Bitmap[]{bm, null};
        // the badge's white number stays with the badge: white pixels inside the red's bounds
        int l = w, t = h, r = -1, b = -1;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            if (badge[y * w + x] != 0) {
                if (x < l) l = x;
                if (x > r) r = x;
                if (y < t) t = y;
                if (y > b) b = y;
            }
        }
        for (int y = t; y <= b; y++) for (int x = l; x <= r; x++) {
            int i = y * w + x;
            if (px[i] != 0) { badge[i] = px[i]; px[i] = 0; }
        }
        Bitmap icon = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
        Bitmap bad = Bitmap.createBitmap(badge, w, h, Bitmap.Config.ARGB_8888);
        return new Bitmap[]{icon, bad};
    }

    /** Light icons on Facebook's bar mean a dark theme (Facebook's own dark mode, not the phone's). */
    private boolean darkFromIcons(List<Bitmap> shots) {
        double sum = 0;
        int n = 0;
        for (int k = 0; k < shots.size(); k++) {
            if (k == selected) continue;  // the selected icon is blue
            Bitmap bm = shots.get(k);
            if (picture(bm)) continue;
            for (int y = 0; y < bm.getHeight(); y += 2) for (int x = 0; x < bm.getWidth(); x += 2) {
                int p = bm.getPixel(x, y);
                if (Color.alpha(p) < 200 || badgeRed(p)) continue;
                sum += 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p);
                n++;
            }
        }
        if (n == 0) {
            int ui = act.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            return ui == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }
        return sum / n > 128;
    }

    /**
     * Takes the tab icons again (selection changed, a badge came or went). Each picture is kept as
     * that tab's selected or unselected form, by what Facebook shows for it now, so a later switch
     * can fade between the two forms right away, with the capsule, instead of waiting for Facebook.
     */
    private void refreshIcons() {
        if (icons.size() != fbTabs.size()) return;
        int sel = fbSelected();
        for (int i = 0; i < fbTabs.size(); i++) {
            View tab = fbTabs.get(i);
            if (tab.getWidth() == 0 || tab.getHeight() == 0) continue;
            setIcon(i, snapshot(tab), i == sel);
        }
        visuals();
    }

    private void setIcon(int i, Bitmap bm, boolean on) {
        boolean pic = picture(bm);
        Bitmap[] parts = pic ? new Bitmap[]{bm, null} : split(bm);
        Bitmap had = on ? onBmp.get(i) : offBmp.get(i);
        if (on) onBmp.set(i, parts[0]);
        else offBmp.set(i, parts[0]);
        if (had == null || !had.sameAs(parts[0])) saveForm(i, parts[0], on);
        showForms(i, parts, pic);
    }

    /** Puts tab [i]'s stored forms (and the badge in [parts], if any) on its views. */
    private void showForms(int i, Bitmap[] parts, boolean pic) {
        // a form not seen yet borrows the other one
        Bitmap off = offBmp.get(i) != null ? offBmp.get(i) : parts[0];
        Bitmap onb = onBmp.get(i) != null ? onBmp.get(i) : parts[0];
        ImageView iv = icons.get(i), ivOn = iconsOn.get(i), halo = halos.get(i), badge = badges.get(i);
        iv.setImageDrawable(new BitmapDrawable(act.getResources(), off));
        ivOn.setImageDrawable(new BitmapDrawable(act.getResources(), onb));
        halo.setImageDrawable(new BitmapDrawable(act.getResources(), onb));
        if (parts[1] != null) {
            badge.setImageDrawable(new BitmapDrawable(act.getResources(), parts[1]));
            badge.setVisibility(View.VISIBLE);
        } else {
            badge.setImageDrawable(null);
            badge.setVisibility(View.GONE);
        }
        tinted.set(i, !pic);
        int size = dp(pic ? 28 : 26);
        // the icon keeps its own proportions; the box is a square around the larger side
        for (View v : new View[]{iv, ivOn, halo, badge}) {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp.width != size || lp.height != size) {
                lp.width = size;
                lp.height = size;
                v.setLayoutParams(lp);
            }
        }
    }

    /**
     * Each form is also kept on disk, by the tab's name and the theme, so after a restart the
     * first switch already has the form of the tab Facebook opened on.
     */
    private java.io.File formFile(int i, boolean on) {
        CharSequence cd = fbTabs.get(i).getContentDescription();
        String name = (cd == null ? "tab" + i : Integer.toHexString(cd.toString().hashCode()))
            + "_" + (night ? "d" : "l") + "_" + (on ? "on" : "off") + ".png";
        java.io.File dir = new java.io.File(act.getCacheDir(), "fbglass_icons");
        if (!dir.isDirectory()) dir.mkdirs();
        return new java.io.File(dir, name);
    }

    private void saveForm(int i, Bitmap bm, boolean on) {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(formFile(i, on))) {
            bm.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (Throwable ignored) {
        }
    }

    /** Fills in a form of tab [i] not seen in this run from the one kept on disk. */
    private void loadMissingForm(int i) {
        try {
            boolean on = onBmp.get(i) == null;
            if (!on && offBmp.get(i) != null) return;
            java.io.File f = formFile(i, on);
            if (!f.isFile()) return;
            Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getPath());
            if (bm == null) return;
            bm = bm.copy(Bitmap.Config.ARGB_8888, false);
            if (on) onBmp.set(i, bm);
            else offBmp.set(i, bm);
            Bitmap other = on ? offBmp.get(i) : onBmp.get(i);
            Drawable badgeNow = badges.get(i).getDrawable();
            Bitmap badgeBm = badgeNow instanceof BitmapDrawable ? ((BitmapDrawable) badgeNow).getBitmap() : null;
            showForms(i, new Bitmap[]{other, badgeBm}, !tinted.get(i));
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ the glass bar

    private void buildGlass() {
        selected = fbSelected();
        if (selected < 0) selected = 0;
        List<Bitmap> shots = new ArrayList<>();
        for (View tab : fbTabs) shots.add(snapshot(tab));
        night = darkFromIcons(shots);

        boolean lensOn = Build.VERSION.SDK_INT >= 33 && stage == Stage.FULL;
        if (lensOn) {
            try {
                lens = new LensEffect(content);
                lens.setParams(dp(30), dp(30), 0.06f);
                lens.setRim(Color.argb(150, 255, 255, 255), 2.2f * d);
                lens.setGlobal(false, 1f);
            } catch (Throwable t) {
                lens = null;
                lensOn = false;
            }
        }
        dock = new FrameLayout(act);
        dock.setClipChildren(false);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.BOTTOM);
        dlp.leftMargin = dp(16);
        dlp.rightMargin = dp(16);
        dlp.bottomMargin = navBottom() + dp(12);
        decor.addView(dock, dlp);

        glassBar = new FrameLayout(act);
        glassBar.setClipChildren(false);
        barBg = new HoleDrawable(GlassSkin.forSurface(d, night, lensOn));
        glassBar.setBackground(barBg);
        dock.addView(glassBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // resting capsule: frosted; pressed: clear liquid glass
        capsule = new View(act);
        capFrost = new GradientDrawable();
        capFrost.setCornerRadius(dp(100));
        capFrost.setColor(night ? Color.argb(46, 255, 255, 255) : Color.argb(22, 0, 0, 0));
        capGlass = new GlassSkin(d);
        capGlass.setTint(0.12f, null);
        capGlass.setRim(true);
        capGlass.setContentColor(night ? Color.WHITE : Color.argb(200, 255, 255, 255));
        capGlass.setAlpha(0);
        capsule.setBackground(new LayerDrawable(new Drawable[]{capFrost, capGlass}));
        glassBar.addView(capsule, new FrameLayout.LayoutParams(0, dp(46), Gravity.CENTER_VERTICAL));
        capsule.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (!capLayout) safe(this::layoutCapsule);
        });

        items = new LinearLayout(act);
        items.setOrientation(LinearLayout.HORIZONTAL);
        glassBar.addView(items, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        for (int i = 0; i < fbTabs.size(); i++) {
            View tab = fbTabs.get(i);
            FrameLayout item = new FrameLayout(act);
            item.setClipChildren(false);
            item.setContentDescription(tab.getContentDescription());
            ImageView halo = new ImageView(act);
            halo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            halo.setAlpha(0f);
            if (Build.VERSION.SDK_INT >= 31) halo.setRenderEffect(RenderEffect.createBlurEffect(5 * d, 5 * d, Shader.TileMode.DECAL));
            item.addView(halo, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            ImageView iv = new ImageView(act);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            item.addView(iv, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            ImageView ivOn = new ImageView(act);
            ivOn.setScaleType(ImageView.ScaleType.FIT_CENTER);
            ivOn.setAlpha(0f);
            item.addView(ivOn, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            ImageView badge = new ImageView(act);
            badge.setScaleType(ImageView.ScaleType.FIT_CENTER);
            badge.setVisibility(View.GONE);
            item.addView(badge, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            items.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            itemViews.add(item);
            icons.add(iv);
            iconsOn.add(ivOn);
            offBmp.add(null);
            onBmp.add(null);
            halos.add(halo);
            badges.add(badge);
            tinted.add(true);
            setIcon(i, shots.get(i), i == selected);
            loadMissingForm(i);
        }
        // the icons as seen through the pressed drop, magnified
        ghostIcons = new GhostIcons(act);
        List<View> ghosts = new ArrayList<>();
        for (int i = 0; i < icons.size(); i++) { ghosts.add(icons.get(i)); ghosts.add(iconsOn.get(i)); ghosts.add(badges.get(i)); }
        ghostIcons.icons = ghosts;
        glassBar.addView(ghostIcons, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        items.setOnTouchListener((v, ev) -> {
            final boolean[] res = {true};
            safe(() -> res[0] = onTouch(ev));
            return res[0];
        });
        nextRefresh = android.os.SystemClock.uptimeMillis() + 2000;
        dock.post(() -> safe(() -> placeCapsule(false)));
    }

    private int navBottom() {
        WindowInsets in = decor.getRootWindowInsets();
        if (in == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) return in.getInsets(WindowInsets.Type.navigationBars()).bottom;
        return in.getSystemWindowInsetBottom();
    }

    private boolean imeOpen() {
        WindowInsets in = decor.getRootWindowInsets();
        return in != null && Build.VERSION.SDK_INT >= 30 && in.isVisible(WindowInsets.Type.ime());
    }

    private int fbSelected() {
        for (int i = 0; i < fbTabs.size(); i++) {
            View t = fbTabs.get(i);
            if (t.isSelected() || anySelectedChild(t)) return i;
        }
        return -1;
    }

    private static boolean anySelectedChild(View v) {
        if (!(v instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.isSelected() || anySelectedChild(c)) return true;
        }
        return false;
    }

    /** The view in [tab] that takes the tap: the tab, or the first clickable view inside it. */
    private static View clickable(View tab, boolean longClick) {
        if (longClick ? tab.isLongClickable() : (tab.isClickable() || tab.hasOnClickListeners())) return tab;
        if (tab instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) tab;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = clickable(g.getChildAt(i), longClick);
                if (f != null) return f;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ every frame

    private void frame() {
        if (row == null || !row.isAttachedToWindow() || bar == null || !bar.isAttachedToWindow()) {
            // Facebook rebuilt its bar: attach to the new one
            if (!rebind()) {
                hideDock();
                return;
            }
        }
        if (!atBottom(row) && row.getTranslationY() == 0f && row.isShown()) {
            // the tab bar moved to the top: that one stays Facebook's
            if (bar.getAlpha() == 0f) bar.setAlpha(barAlpha);
            hideDock();
            return;
        }
        fold();
        // Facebook hides or slides away its bar on some screens (viewers, scrolling): so do we
        row.getLocationInWindow(loc);
        // half of the row slid off the window's bottom counts as hidden
        boolean onScreen = loc[1] + row.getHeight() * 0.5f < decor.getHeight() - dp(2);
        boolean fbShown = row.isShown() && onScreen && !imeOpen();
        float target = fbShown ? 1f : 0f;
        if (dock.getTag() == null || (Float) dock.getTag() != target) {
            dock.setTag(target);
            dock.animate().cancel();
            if (fbShown) {
                dock.setVisibility(View.VISIBLE);
                dock.animate().alpha(1f).translationY(0f).setDuration(240).start();
            } else {
                dock.animate().alpha(0f).translationY(dp(24)).setDuration(160)
                    .withEndAction(() -> { if (dock != null) dock.setVisibility(View.GONE); }).start();
            }
        }
        FrameLayout.LayoutParams dlp = (FrameLayout.LayoutParams) dock.getLayoutParams();
        int bm = navBottom() + dp(12);
        if (dlp.bottomMargin != bm) {
            dlp.bottomMargin = bm;
            dock.setLayoutParams(dlp);
        }
        long now = android.os.SystemClock.uptimeMillis();
        // follow Facebook's own selection (e.g. after the back button)
        if (pressTarget == 0f && !dragging) {
            int s = fbSelected();
            if (s >= 0 && s != selected) {
                selected = s;
                placeCapsule(true);
                // the stored forms cover the switch; the new pictures are taken once Facebook's
                // own icon change has finished
                nextRefresh = Math.min(nextRefresh, now + 600);
            }
        }
        if (now >= nextRefresh && pressP < 0.01f && fbShown) {
            nextRefresh = now + 2500;
            refreshIcons();
        }
        if (dock.getWidth() > 0) {
            ViewGroup.LayoutParams il = items.getLayoutParams();
            if (il.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                il.width = ViewGroup.LayoutParams.MATCH_PARENT;
                items.setLayoutParams(il);
            }
            layoutCapsule();
        }
        updateLens();
    }

    private void hideDock() {
        if (dock != null && dock.getVisibility() != View.GONE) {
            dock.animate().cancel();
            dock.setVisibility(View.GONE);
            dock.setTag(0f);
        }
        updateLens();
    }

    /** Finds Facebook's new row of tabs; false while it isn't there yet. */
    private boolean rebind() {
        if (lostFrames++ % 15 != 0) return false;
        View nr = findRow(decor);
        if (nr == null || nr.getWidth() == 0 || nr.getHeight() == 0) return false;
        List<View> tabs = tabsIn(nr);
        if (tabs.size() < 3) return false;
        View nb = barOf(nr, decor.getHeight());
        if (bar != null && nb != bar) bar.setAlpha(barAlpha);
        if (tabs.size() != itemViews.size()) {
            // a different set of tabs: build the glass bar again from the new icons
            removeGlass();
            installed = false;
            row = nr;
            return false;
        }
        lostFrames = 0;
        fbTabs.clear();
        fbTabs.addAll(tabs);
        row = nr;
        bar = nb;
        barAlpha = bar.getAlpha() > 0f ? bar.getAlpha() : 1f;
        fold();
        nextRefresh = 0L;
        return true;
    }

    private final RectF tmp = new RectF();

    private void rectOf(View v, RectF out) {
        v.getLocationInWindow(loc);
        content.getLocationInWindow(loc2);
        float l = loc[0] - loc2[0], t = loc[1] - loc2[1];
        out.set(l, t, l + v.getWidth() * v.getScaleX(), t + v.getHeight() * v.getScaleY());
    }

    private void updateLens() {
        LensEffect l = lens;
        if (l == null || dock == null) return;
        boolean on = dock.getVisibility() == View.VISIBLE && dock.getAlpha() > 0.02f;
        if (on && pressP > 0.01f && capsule.getWidth() > 0) {
            float st = Math.max(0f, Math.min(1f, pressP * 1.4f));
            l.setSlot0Lens(st);
            rectOf(capsule, tmp);
            l.setSlot(0, tmp.left, tmp.top, tmp.right, tmp.bottom, tmp.height() / 2f, 2 * d * (1f - st), st * dock.getAlpha(), 0f);
        } else {
            l.clearSlot(0);
        }
        if (on && glassBar.getWidth() > 0) {
            rectOf(glassBar, tmp);
            l.setSlot(2, tmp.left, tmp.top, tmp.right, tmp.bottom, tmp.height() / 2f, 2 * d, dock.getAlpha(), 0f);
        } else {
            l.clearSlot(2);
        }
        l.apply();
    }

    // ------------------------------------------------------------------ capsule (spring physics, as in Lucent)

    private float capX, capV, capTarget, pressP, pressV, pressTarget, stretch;
    private boolean capRunning, capLayout, dragging, longPressed;
    private long capLast;
    private float downX;
    private int lastTick = -1;
    private final RectF capRect = new RectF();

    private int count() { return itemViews.size(); }
    private float tabW() { return dock == null ? 0f : dock.getWidth() / (float) Math.max(1, count()); }
    private float tabCenter(int i) { return tabW() * i + tabW() / 2f; }

    private final Choreographer.FrameCallback capFrame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long now) {
            if (failed || dock == null) {
                capRunning = false;
                capLast = 0;
                return;
            }
            safe(() -> stepFrame(now));
        }
    };

    private void stepFrame(long now) {
        float dt = capLast == 0 ? 1f / 120f : Math.max(0.001f, Math.min(1f / 30f, (now - capLast) / 1e9f));
        capLast = now;
        step(dt);
        visuals();
        if (Math.abs(capX - capTarget) < 0.3f && Math.abs(capV) < 4 * d && Math.abs(pressP - pressTarget) < 0.002f
            && Math.abs(pressV) < 0.02f && stretch < 0.002f) {
            capX = capTarget; capV = 0; pressP = pressTarget; pressV = 0; stretch = 0;
            capRunning = false;
            capLast = 0;
            visuals();
        } else {
            Choreographer.getInstance().postFrameCallback(capFrame);
        }
    }

    private void startCapsule() {
        if (capRunning) return;
        capRunning = true;
        capLast = 0;
        Choreographer.getInstance().postFrameCallback(capFrame);
    }

    private void step(float dt) {
        float kx = dragging ? 1100f : 420f, zx = dragging ? 0.92f : 0.74f;
        boolean growing = pressTarget > pressP;
        float kp = growing ? 750f : 440f, zp = growing ? 0.55f : 0.82f;
        float h = dt / 4f;
        for (int i = 0; i < 4; i++) {
            float ax = -kx * (capX - capTarget) - 2f * zx * (float) Math.sqrt(kx) * capV;
            capV += ax * h;
            capX += capV * h;
            float ap = -kp * (pressP - pressTarget) - 2f * zp * (float) Math.sqrt(kp) * pressV;
            pressV += ap * h;
            pressP += pressV * h;
        }
        float want = Math.max(0f, Math.min(1f, Math.abs(capV) / (1400 * d)));
        stretch += (want - stretch) * (1f - (float) Math.exp(-dt * 18f));
        if (stretch < 0.001f && want == 0f) stretch = 0f;
    }

    private void placeCapsule(boolean animate) {
        if (dock == null || dock.getWidth() == 0) return;
        ViewGroup.LayoutParams lp = capsule.getLayoutParams();
        int iw = (int) (tabW() - 8 * d);
        if (lp.width != iw) {
            lp.width = iw;
            capsule.setLayoutParams(lp);
        }
        capTarget = tabCenter(selected);
        if (!animate || capX == 0f) {
            capX = capTarget;
            capV = 0;
            if (!capRunning) {
                visuals();
                return;
            }
        }
        startCapsule();
    }

    private void layoutCapsule() {
        if (dock == null || capsule == null || glassBar == null) return;
        float p = Math.max(0f, pressP);
        float iw = tabW() - 8 * d, ih = 46 * d, barW = dock.getWidth();
        if (iw <= 0) return;
        float wf = 1f + 0.2f * p + 0.16f * stretch;
        float hf = Math.min(1.4f, 1f + 0.34f * p - 0.1f * stretch);
        float l = capX - iw * wf / 2f, r = capX + iw * wf / 2f;
        float out = 2.5f * d - 7f * d * Math.min(1f, p);
        if (l < out) l = out;
        if (r > barW - out) r = barW - out;
        if (r - l < iw * 0.8f) r = l + iw * 0.8f;
        float cy = glassBar.getHeight() / 2f, hh = ih * hf / 2f;
        capRect.set(l, cy - hh, r, cy + hh);
        capLayout = true;
        capsule.layout(Math.round(l), Math.round(cy - hh), Math.round(r), Math.round(cy + hh));
        capLayout = false;
    }

    private void visuals() {
        if (dock == null || capsule == null || itemViews.isEmpty()) return;
        float p = Math.max(0f, pressP);
        layoutCapsule();
        capFrost.setAlpha((int) (255 * Math.max(0f, Math.min(1f, 1f - p))));
        capGlass.setAlpha((int) (255 * Math.max(0f, Math.min(1f, p))));
        float tw = tabW();
        if (dragging && tw > 0) {
            int idx = Math.max(0, Math.min(count() - 1, (int) (capX / tw)));
            if (idx != lastTick) {
                lastTick = idx;
                dock.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        }
        int text = night ? Color.WHITE : 0xFF1D1F24;
        int glow = night ? Color.WHITE : Color.argb(255, 40, 44, 52);
        int dim = (text & 0x00FFFFFF) | (150 << 24);
        for (int i = 0; i < count(); i++) {
            float tc = tw * i + tw / 2f;
            float near = Math.max(0f, Math.min(1f, 1f - Math.abs(tc - capX) / Math.max(1f, tw)));
            // pressed: the icons under the drop look magnified
            float s = 1f + 0.16f * Math.min(1.2f, p) * near;
            View item = itemViews.get(i);
            item.setScaleX(s);
            item.setScaleY(s);
            ImageView iv = icons.get(i), ivOn = iconsOn.get(i), halo = halos.get(i);
            // the filled form comes in as the capsule arrives and goes as it leaves
            float fill = near * near * (3f - 2f * near);
            boolean two = onBmp.get(i) != null && offBmp.get(i) != null;
            iv.setAlpha(two ? 1f - fill : 1f);
            ivOn.setAlpha(two ? fill : 0f);
            if (tinted.get(i)) {
                int c = blend(dim, glow, near);
                iv.setColorFilter(c, PorterDuff.Mode.SRC_IN);
                ivOn.setColorFilter(c, PorterDuff.Mode.SRC_IN);
                halo.setColorFilter(glow, PorterDuff.Mode.SRC_IN);
                halo.setAlpha(near * (night ? 0.95f : 0.45f));
            } else {
                iv.clearColorFilter();
                ivOn.clearColorFilter();
                halo.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
                halo.setAlpha(near * 0.8f);
            }
            halo.setScaleX(1.12f);
            halo.setScaleY(1.12f);
        }
        // under the pressed drop the icons are shown magnified by the ghost layer
        boolean g = ghostIcons != null && p > 0.01f && capsule.getWidth() > 0;
        if (g) {
            capsule.getLocationInWindow(cutTmp);
            ghostIcons.capWin.set(cutTmp[0], cutTmp[1], cutTmp[0] + capsule.getWidth(), cutTmp[1] + capsule.getHeight());
        } else if (ghostIcons != null) {
            ghostIcons.capWin.setEmpty();
        }
        if (ghostIcons != null) {
            ghostIcons.on = g;
            ghostIcons.magnify = 1f + 0.1f * Math.min(1.2f, p);
            for (ImageView iv : icons) GhostIcons.cutUnder(iv, ghostIcons.capWin, g, cutTmp);
            for (ImageView iv : iconsOn) GhostIcons.cutUnder(iv, ghostIcons.capWin, g, cutTmp);
            for (ImageView bv : badges) GhostIcons.cutUnder(bv, ghostIcons.capWin, g, cutTmp);
            ghostIcons.invalidate();
        }
        if (p > 0.01f) barBg.setHole(capRect, capRect.height() / 2f, Math.min(1f, p));
        else barBg.setHole(null, 0f, 1f);
        decor.invalidate();
    }

    private static int blend(int a, int b, float t) {
        float u = 1f - t;
        return Color.argb((int) (Color.alpha(a) * u + Color.alpha(b) * t), (int) (Color.red(a) * u + Color.red(b) * t),
            (int) (Color.green(a) * u + Color.green(b) * t), (int) (Color.blue(a) * u + Color.blue(b) * t));
    }

    private final Runnable longPress = () -> safe(this::doLongPress);

    private void doLongPress() {
        if (dragging || dock == null) return;
        int i = Math.max(0, Math.min(count() - 1, (int) (downX / tabW())));
        longPressed = true;
        pressTarget = 0f;
        startCapsule();
        dock.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        try {
            View target = clickable(fbTabs.get(i), true);
            if (target != null) target.performLongClick();
        } catch (Throwable ignored) { }
    }

    private boolean onTouch(MotionEvent ev) {
        float tw = tabW();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (items.getParent() != null) items.getParent().requestDisallowInterceptTouchEvent(true);
                downX = ev.getX();
                dragging = false;
                longPressed = false;
                lastTick = (int) (ev.getX() / tw);
                pressTarget = 1f;
                startCapsule();
                items.postDelayed(longPress, 480);
                break;
            case MotionEvent.ACTION_MOVE:
                if (longPressed) break;
                if (!dragging && Math.abs(ev.getX() - downX) > ViewConfiguration.get(act).getScaledTouchSlop()) {
                    dragging = true;
                    items.removeCallbacks(longPress);
                }
                if (dragging) {
                    capTarget = Math.max(tabCenter(0), Math.min(tabCenter(count() - 1), ev.getX()));
                    startCapsule();
                }
                break;
            case MotionEvent.ACTION_UP: {
                items.removeCallbacks(longPress);
                if (longPressed) {
                    longPressed = false;
                    placeCapsule(true);
                    break;
                }
                float x = dragging ? capTarget : ev.getX();
                int i = Math.max(0, Math.min(count() - 1, (int) (x / tw)));
                dragging = false;
                pressTarget = 0f;
                if (i != selected) dock.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                selected = i;
                placeCapsule(true);
                // Facebook does the rest (switching, scrolling to the top on a second tap)
                try {
                    View target = clickable(fbTabs.get(i), false);
                    if (target != null) target.performClick();
                } catch (Throwable t) {
                    Log.e(TAG, "tab click", t);
                }
                nextRefresh = Math.min(nextRefresh, android.os.SystemClock.uptimeMillis() + 600);
                startCapsule();
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                items.removeCallbacks(longPress);
                dragging = false;
                longPressed = false;
                pressTarget = 0f;
                placeCapsule(true);
                break;
        }
        return true;
    }

    // ------------------------------------------------------------------ undo

    private void restore() {
        failed = true;
        try {
            if (bar != null) bar.setAlpha(barAlpha);
        } catch (Throwable ignored) { }
        removeGlass();
        try { if (decor != null) decor.getViewTreeObserver().removeOnPreDrawListener(this); } catch (Throwable ignored) { }
    }

    private void removeGlass() {
        try { Choreographer.getInstance().removeFrameCallback(capFrame); } catch (Throwable ignored) { }
        capRunning = false;
        capLast = 0;
        try { if (items != null) items.removeCallbacks(longPress); } catch (Throwable ignored) { }
        try { if (dock != null) { dock.animate().cancel(); decor.removeView(dock); } } catch (Throwable ignored) { }
        try { if (lens != null) lens.clear(); } catch (Throwable ignored) { }
        dock = null;
        glassBar = null;
        capsule = null;
        items = null;
        lens = null;
        ghostIcons = null;
        capX = 0f;
        pressP = 0f;
        pressTarget = 0f;
        itemViews.clear();
        icons.clear();
        iconsOn.clear();
        offBmp.clear();
        onBmp.clear();
        halos.clear();
        badges.clear();
        tinted.clear();
    }
}
