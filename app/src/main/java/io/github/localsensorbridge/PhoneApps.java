package io.github.localsensorbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native launcher and app manager for installed PhoneHW applications. */
public final class PhoneApps extends Activity {
    // The DSH Go default Mist Glass colors. Flutter theme packs are not available in this Activity.
    private static final class Palette {
        final boolean dark;
        final int top, bottom, surface, border, text, muted, accent, accentFill, button, danger, dangerFill;
        final int track, thumb, ripple;

        Palette(boolean dark) {
            this.dark = dark;
            top = dark ? 0xFF1D222C : 0xFFEBF1FE;
            bottom = dark ? 0xFF1B1C23 : 0xFFF6F7FC;
            surface = dark ? 0xFF272C36 : 0xFFFBFCFF;
            border = dark ? 0xFF343841 : 0xFFDCE0E8;
            text = dark ? 0xFFE6E9F0 : 0xFF1E232E;
            muted = dark ? 0xFFB6BBC5 : 0xFF4F5562;
            accent = dark ? 0xFF97B1F0 : 0xFF4B67B4;
            accentFill = dark ? 0xFF2E3C5F : 0xFFDEE8FF;
            button = dark ? 0xFF343944 : 0xFFE7EBF4;
            danger = dark ? 0xFFE69089 : 0xFFA54743;
            dangerFill = dark ? 0xFF542C29 : 0xFFFFE2E0;
            track = dark ? 0x12FFFFFF : 0x0F1E232E;
            thumb = dark ? 0x33FFFFFF : Color.WHITE;
            ripple = dark ? 0x22FFFFFF : 0x184B67B4;
        }
    }

    private Palette colors;

    private enum Section { ACTIVE, ARCHIVED, RETAINED }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private LinearLayout content;
    private LinearLayout items;
    private Button tabActive;
    private Button tabArchived;
    private Button tabRetained;
    private TextView summaryLine;
    private TextView stateTitle;
    private TextView stateDetail;
    private ProgressBar progress;
    private Button retry;
    private Section section = Section.ACTIVE;
    private Catalog currentCatalog;
    private boolean loading, refreshQueued, resumed;
    private int dialogRequest;
    private AlertDialog managementDialog;
    private ScrollView scroll;
    private int savedScroll;

    private static final class AppEntry {
        final String id;
        final String title;
        final String version;
        final String description;
        final long revision;
        final boolean archived;
        final boolean retained;
        final boolean busy;
        final boolean hasError;
        final long storageBytes;
        final long dataBytes;
        final int versionCount;
        final long reclaimableBytes;

        AppEntry(String id, String title, String version, String description, long revision,
                 boolean archived, boolean retained, boolean busy, boolean hasError,
                 long storageBytes, long dataBytes, int versionCount, long reclaimableBytes) {
            this.id = id;
            this.title = title;
            this.version = version;
            this.description = description;
            this.revision = revision;
            this.archived = archived;
            this.retained = retained;
            this.busy = busy;
            this.hasError = hasError;
            this.storageBytes = storageBytes;
            this.dataBytes = dataBytes;
            this.versionCount = versionCount;
            this.reclaimableBytes = reclaimableBytes;
        }
    }

    private static final class Catalog {
        final List<AppEntry> active = new ArrayList<>();
        final List<AppEntry> archived = new ArrayList<>();
        final List<AppEntry> retained = new ArrayList<>();
        long totalBytes;
        long reclaimableBytes;
        long retainedBytes;
        boolean partial;
    }

    @Override
    protected void onCreate(Bundle state) {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        colors = new Palette(dark);
        if (state != null) {
            section = Section.valueOf(state.getString("section", Section.ACTIVE.name()));
            savedScroll = state.getInt("scroll");
        }
        Intent incoming = getIntent();
        if (Intent.ACTION_VIEW.equals(incoming.getAction())) {
            String appId = AppShortcut.parse(incoming.getDataString());
            if (appId != null) {
                openApp(appId);
                return;
            }
        }
        buildScreen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (content != null) loadApps();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("section", section.name());
        if (scroll != null) state.putInt("scroll", currentCatalog == null ? savedScroll : scroll.getScrollY());
    }

    @Override protected void onPause() {
        resumed = false;
        dialogRequest++;
        if (managementDialog != null) managementDialog.dismiss();
        managementDialog = null;
        super.onPause();
    }

    int beginDialog() { return ++dialogRequest; }

    boolean isCurrentDialog(int request) {
        return resumed && request == dialogRequest && !isFinishing() && !isDestroyed();
    }

    void showManagementDialog(AlertDialog next) {
        if (!resumed || isFinishing() || isDestroyed()) return;
        if (managementDialog != null) managementDialog.dismiss();
        managementDialog = next;
        next.setOnDismissListener(d -> {
            if (managementDialog == next) managementDialog = null;
        });
        next.show();
        Button cancel = next.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (cancel != null) cancel.setTextColor(colors.accent);
        Button confirm = next.getButton(AlertDialog.BUTTON_POSITIVE);
        if (confirm != null) confirm.setTextColor(colors.danger);
    }

    private void styleSystemBars(boolean dark) {
        Window window = getWindow();
        window.setStatusBarColor(colors.top);
        window.setNavigationBarColor(colors.bottom);
        WindowInsetsController bars = window.getInsetsController();
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(dark ? 0 : mask, mask);
    }

    private void buildScreen() {
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{colors.top, colors.bottom}));

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.MATCH_PARENT));

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        Button back = pillButton("返回", "返回上一页", Color.TRANSPARENT, colors.accent);
        back.setOnClickListener(view -> finish());
        headerRow.addView(back, params(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView title = label("我的应用", 17, colors.text);
        title.setGravity(Gravity.CENTER);
        title.setAccessibilityHeading(true);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headerRow.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button refresh = pillButton("刷新", "刷新应用列表", Color.TRANSPARENT, colors.accent);
        refresh.setOnClickListener(view -> loadApps());
        headerRow.addView(refresh, params(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(headerRow);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackground(shape(colors.track, Color.TRANSPARENT, dp(48)));
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        tabActive = tabButton("已安装", Section.ACTIVE);
        tabArchived = tabButton("已归档", Section.ARCHIVED);
        tabRetained = tabButton("保留数据", Section.RETAINED);
        tabs.addView(tabActive, tabParams(false));
        tabs.addView(tabArchived, tabParams(false));
        tabs.addView(tabRetained, tabParams(false));
        LinearLayout.LayoutParams tabRow = params(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tabRow.topMargin = dp(8);
        content.addView(tabs, tabRow);
        updateTabStyles();

        LinearLayout summary = new LinearLayout(this);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setPadding(dp(4), dp(4), 0, dp(4));
        summaryLine = label("", 13, colors.muted);
        summary.addView(summaryLine, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button settings = pillButton("工具设置", "设置网页工具悬浮球", Color.TRANSPARENT, colors.accent);
        settings.setOnClickListener(view -> showToolSettings());
        summary.addView(settings);
        Button storage = pillButton("存储管理", "查看可清理的旧版本和保留数据",
                Color.TRANSPARENT, colors.accent);
        storage.setOnClickListener(view -> showStorage());
        summary.addView(storage);
        content.addView(summary);

        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(ColorStateList.valueOf(colors.accent));
        LinearLayout.LayoutParams progressParams = params(dp(24), dp(24));
        progressParams.topMargin = dp(20);
        progressParams.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(progress, progressParams);

        stateTitle = label("正在读取已安装应用…", 15, colors.muted);
        stateTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stateTitleParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stateTitleParams.topMargin = dp(12);
        content.addView(stateTitle, stateTitleParams);

        stateDetail = label("", 13, colors.muted);
        stateDetail.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stateDetailParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stateDetailParams.topMargin = dp(5);
        content.addView(stateDetail, stateDetailParams);

        retry = pillButton("重试", "重试读取应用列表", colors.accentFill, colors.accent);
        retry.setPadding(dp(20), 0, dp(20), 0);
        retry.setOnClickListener(view -> loadApps());
        LinearLayout.LayoutParams retryParams = params(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        retryParams.gravity = Gravity.CENTER_HORIZONTAL;
        retryParams.topMargin = dp(12);
        content.addView(retry, retryParams);

        items = new LinearLayout(this);
        items.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams itemsParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        content.addView(items, itemsParams);

        setContentView(scroll);
        styleSystemBars(colors.dark);
    }

    private void showToolSettings() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(8), dp(24), dp(8));
        Switch floatingBall = new Switch(this);
        floatingBall.setText("网页工具悬浮球");
        floatingBall.setChecked(ToolMenuSettings.floatingBallEnabled(this));
        floatingBall.setOnCheckedChangeListener((button, enabled) ->
                ToolMenuSettings.setFloatingBallEnabled(this, enabled));
        body.addView(floatingBall);
        TextView hint = label("适用于所有网页工具；重新打开工具后生效。", 13, colors.muted);
        hint.setPadding(0, dp(8), 0, 0);
        body.addView(hint);
        showManagementDialog(new AlertDialog.Builder(this).setTitle("工具设置")
                .setView(body).setNegativeButton("完成", null).create());
    }

    private LinearLayout.LayoutParams tabParams(boolean gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
        if (gap) p.setMarginStart(dp(8));
        return p;
    }

    private Button tabButton(String label, Section target) {
        Button button = pillButton(label, "切换到" + label, Color.TRANSPARENT, colors.muted);
        button.setTextSize(13.5f);
        button.setMaxLines(1);
        button.setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setOnClickListener(view -> {
            if (section == target) return;
            dialogRequest++;
            savedScroll = 0;
            scroll.scrollTo(0, 0);
            section = target;
            updateTabStyles();
            if (currentCatalog != null) showCatalog(currentCatalog, section);
            else if (!loading) loadApps();
        });
        return button;
    }

    private void updateTabStyles() {
        styleTab(tabActive, section == Section.ACTIVE);
        styleTab(tabArchived, section == Section.ARCHIVED);
        styleTab(tabRetained, section == Section.RETAINED);
    }

    private void styleTab(Button tab, boolean selected) {
        tab.setSelected(selected);
        tab.setBackground(ripple(shape(selected ? colors.thumb : Color.TRANSPARENT, Color.TRANSPARENT, dp(48))));
        tab.setTextColor(selected ? colors.text : colors.muted);
        tab.setTypeface(Typeface.create(selected ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
    }

    private void loadApps() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        if (loading) {
            refreshQueued = true;
            return;
        }
        loading = true;
        if (currentCatalog == null) showLoading();
        loader.execute(() -> {
            try {
                JSONObject response = AppStore.handle(getApplicationContext(),
                        new JSONObject().put("op", "list"), null);
                Catalog catalog = readCatalog(response);
                mainHandler.post(() -> finishLoading(catalog));
                reconcilePinned(getApplicationContext(), catalog);
            } catch (Exception failure) {
                mainHandler.post(() -> finishLoading(null));
            }
        });
    }

    private void finishLoading(Catalog catalog) {
        loading = false;
        boolean reload = refreshQueued;
        refreshQueued = false;
        if (!resumed || isFinishing() || isDestroyed()) return;
        if (reload) loadApps();
        else if (catalog != null) {
            showCatalog(catalog, section);
            if (savedScroll > 0) {
                scroll.post(() -> {
                    scroll.scrollTo(0, savedScroll);
                    savedScroll = 0;
                });
            }
        } else if (currentCatalog == null) showState("暂时无法读取应用", "请稍后重试。", true);
        else Toast.makeText(this, "刷新列表失败，当前为上次结果", Toast.LENGTH_SHORT).show();
    }

    private Catalog readCatalog(JSONObject response) throws JSONException {
        JSONArray source = response.optJSONArray("apps");
        if (source == null) throw new JSONException("missing apps");
        Catalog catalog = new Catalog();
        for (int i = 0; i < source.length(); i++) {
            JSONObject app = source.optJSONObject(i);
            if (app == null) continue;
            boolean isArchived = app.optBoolean("archived");
            long storageBytes = app.optLong("storageBytes", -1);
            long dataBytes = app.optLong("dataBytes", -1);
            catalog.totalBytes += Math.max(0, storageBytes);
            catalog.partial |= storageBytes < 0 || !app.has("reclaimableBytes");
            if (app.has("error")) {
                String damagedId = app.optString("id");
                if ("damaged_app".equals(app.optString("error")) && AppShortcut.valid(damagedId)) {
                    AppEntry entry = new AppEntry(damagedId, damagedId, null,
                            app.has("damagedCurrent") ? "应用清单损坏，可在管理中尝试回滚或卸载。"
                                    : "应用状态无法读取，暂时不能管理，请刷新或检查存储。",
                            app.has("damagedCurrent") ? app.optLong("revision", -1) : -1,
                            isArchived, false, app.optBoolean("busy"), true, storageBytes, dataBytes, 0, -1);
                    (isArchived ? catalog.archived : catalog.active).add(entry);
                }
                continue;
            }
            Object rawId = app.opt("id");
            Object rawVersion = app.opt("current");
            Object rawTitle = app.opt("title");
            Object rawDescription = app.opt("description");
            if (!(rawId instanceof String) || !(rawVersion instanceof String)) continue;
            String id = (String) rawId;
            String version = (String) rawVersion;
            if (!AppShortcut.valid(id) || !version.matches("[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}"))
                continue;
            String title = rawTitle instanceof String && !((String) rawTitle).trim().isEmpty()
                    ? (String) rawTitle : id;
            String description = rawDescription instanceof String ? (String) rawDescription : "";
            AppEntry entry = new AppEntry(id, title, version, description, app.getLong("revision"),
                    isArchived, false, app.optBoolean("busy"), app.has("lastError"),
                    storageBytes, dataBytes, app.optInt("versionCount"), app.optLong("reclaimableBytes", -1));
            if (!entry.busy) catalog.reclaimableBytes += Math.max(0, entry.reclaimableBytes);
            (isArchived ? catalog.archived : catalog.active).add(entry);
        }
        JSONArray saved = response.optJSONArray("retained");
        if (saved != null) {
            for (int i = 0; i < saved.length(); i++) {
                JSONObject item = saved.optJSONObject(i);
                if (item == null || !item.optBoolean("retained")) continue;
                String id = item.optString("id");
                if (!AppShortcut.valid(id)) continue;
                long storageBytes = item.optLong("storageBytes", -1);
                long dataBytes = item.optLong("dataBytes", -1);
                catalog.totalBytes += Math.max(0, storageBytes);
                catalog.retainedBytes += Math.max(0, dataBytes);
                catalog.partial |= storageBytes < 0 || dataBytes < 0;
                catalog.retained.add(new AppEntry(id, id, null,
                        "已卸载，保留本机数据与导入文件；同 ID 重装可继续使用。",
                        item.optLong("revision", -1), false, true, false, false,
                        storageBytes, dataBytes, 0, 0));
            }
        }
        return catalog;
    }

    private void showLoading() {
        items.removeAllViews();
        items.setVisibility(View.GONE);
        progress.setVisibility(View.VISIBLE);
        stateTitle.setVisibility(View.VISIBLE);
        stateTitle.setText("正在读取本机应用…");
        stateDetail.setVisibility(View.VISIBLE);
        stateDetail.setText("");
        retry.setVisibility(View.GONE);
    }

    private void showCatalog(Catalog catalog, Section currentSection) {
        currentCatalog = catalog;
        List<AppEntry> apps = currentSection == Section.ACTIVE ? catalog.active
                : currentSection == Section.ARCHIVED ? catalog.archived : catalog.retained;
        long bytes = currentSection == Section.RETAINED ? catalog.retainedBytes : catalog.totalBytes;
        summaryLine.setText(apps.size() + " 项  ·  "
                + (currentSection == Section.RETAINED ? "保留数据 " : "本机共占 ")
                + (catalog.partial ? "至少 " : "") + ToolMenu.formatBytes(bytes));
        items.removeAllViews();
        progress.setVisibility(View.GONE);
        if (apps.isEmpty()) {
            if (currentSection == Section.ARCHIVED) {
                showState("暂无归档应用", "归档后应用会隐藏到此处，可随时恢复或卸载。", false);
            } else if (currentSection == Section.RETAINED) {
                showState("暂无保留数据", "卸载时若保留了本机数据，可在此彻底清除。", false);
            } else {
                showState("还没有可用应用", "可查看「已归档」，或在对话中让 AI 制作新工具。", false);
            }
            return;
        }
        stateTitle.setVisibility(View.GONE);
        stateDetail.setVisibility(View.GONE);
        retry.setVisibility(View.GONE);
        items.setVisibility(View.VISIBLE);
        for (AppEntry app : apps) items.addView(appCard(app));
    }

    private void showStorage() {
        Catalog catalog = currentCatalog;
        if (catalog == null) {
            if (!loading) loadApps();
            return;
        }
        beginDialog();
        List<AppEntry> candidates = new ArrayList<>();
        for (List<AppEntry> group : List.of(catalog.active, catalog.archived))
            for (AppEntry app : group)
                if (!app.busy && app.reclaimableBytes > 0) candidates.add(app);
        candidates.sort((a, b) -> Long.compare(b.reclaimableBytes, a.reclaimableBytes));
        List<String> labels = new ArrayList<>();
        for (AppEntry app : candidates)
            labels.add("旧版本与快照 · " + app.title + " · " + ToolMenu.formatBytes(app.reclaimableBytes));
        labels.add("查看保留数据（" + catalog.retained.size() + " 个，" + (catalog.partial ? "至少 " : "约 ")
                + ToolMenu.formatBytes(catalog.retainedBytes) + "）");
        showManagementDialog(new AlertDialog.Builder(this)
                .setTitle("本机存储 · 可清理" + (catalog.partial ? "至少 " : "约 ")
                        + ToolMenu.formatBytes(catalog.reclaimableBytes))
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == candidates.size()) {
                        tabRetained.performClick();
                        scroll.scrollTo(0, 0);
                    } else {
                        AppEntry app = candidates.get(which);
                        ToolMenu.showManage(this, app.id, app.title, app.revision, this::loadApps);
                    }
                })
                .setNegativeButton("关闭", null).create());
    }

    private void showState(String title, String detail, boolean canRetry) {
        items.removeAllViews();
        items.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        stateTitle.setVisibility(View.VISIBLE);
        stateTitle.setText(title);
        stateDetail.setVisibility(View.VISIBLE);
        stateDetail.setText(detail);
        retry.setVisibility(canRetry ? View.VISIBLE : View.GONE);
    }

    private View appCard(AppEntry app) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(12));
        card.setBackground(ripple(shape(colors.surface, colors.border, dp(14))));
        boolean installed = app.version != null && !app.retained;
        if (installed && !app.archived) {
            card.setFocusable(true);
            card.setContentDescription(app.title + "，版本 " + app.version + "，点击打开");
            card.setOnClickListener(view -> openApp(app.id));
        }

        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView avatar = label(new AppShortcut(app.id, app.title).initial, 17, colors.accent);
        avatar.setBackground(shape(colors.accentFill, Color.TRANSPARENT, dp(10)));
        avatar.setGravity(Gravity.CENTER);
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams avatarParams = params(dp(40), dp(40));
        avatarParams.setMarginEnd(dp(12));
        titleLine.addView(avatar, avatarParams);
        LinearLayout identity = new LinearLayout(this);
        identity.setOrientation(LinearLayout.VERTICAL);
        TextView title = label(app.title, 15, colors.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        identity.addView(title);
        if (!app.title.equals(app.id)) {
            TextView identifier = label(app.id, 12, colors.muted);
            identifier.setSingleLine(true);
            identifier.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            identity.addView(identifier);
        }
        titleLine.addView(identity, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        String badgeText = app.retained ? "已卸载" : installed ? "v" + app.version : "无法读取";
        int badgeColor = installed || app.retained ? colors.muted : colors.danger;
        int badgeBg = installed || app.retained ? colors.button : colors.dangerFill;
        TextView version = label(badgeText, 12, badgeColor);
        version.setSingleLine(true);
        version.setMaxEms(9);
        version.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        version.setPadding(dp(8), dp(4), dp(8), dp(4));
        version.setBackground(shape(badgeBg, Color.TRANSPARENT, dp(9)));
        LinearLayout.LayoutParams versionParams = params(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        versionParams.leftMargin = dp(10);
        titleLine.addView(version, versionParams);
        card.addView(titleLine);

        StringBuilder meta = new StringBuilder();
        if (app.retained) {
            meta.append("保留数据 ").append(ToolMenu.formatBytes(app.dataBytes));
        } else {
            meta.append("占用 ").append(ToolMenu.formatBytes(app.storageBytes));
            if (app.versionCount > 1) meta.append(" · ").append(app.versionCount).append(" 个版本");
            if (!app.busy && app.reclaimableBytes > 0)
                meta.append(" · 可清理 ").append(ToolMenu.formatBytes(app.reclaimableBytes));
            if (app.busy) meta.append(" · 使用中");
            else if (app.hasError) meta.append(" · 有错误记录");
        }
        TextView metaView = label(meta.toString(), 13, colors.muted);
        LinearLayout.LayoutParams metaParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metaParams.topMargin = dp(8);
        card.addView(metaView, metaParams);

        if (!app.retained && !app.description.trim().isEmpty()) {
            TextView description = label(app.description, 13, colors.muted);
            description.setMaxLines(2);
            description.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams descriptionParams = params(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            descriptionParams.topMargin = dp(4);
            card.addView(description, descriptionParams);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        if (app.retained) {
            Button clear = pillButton("彻底清除数据", app.id + "，彻底清除保留数据",
                    colors.dangerFill, colors.danger);
            clear.setOnClickListener(view ->
                    ToolMenu.confirmClearData(this, app.id, app.revision, app.dataBytes, this::loadApps));
            clear.setEnabled(app.revision >= 0);
            actions.addView(clear, tabParams(false));
        } else {
            Button manage = pillButton("管理", app.title + "，管理版本、归档与清理",
                    colors.button, colors.text);
            manage.setEnabled(app.revision >= 0);
            manage.setOnClickListener(view -> ToolMenu.showManage(this, app.id, app.title, app.revision, this::loadApps));
            actions.addView(manage, tabParams(false));

            if (installed) {
                Button middle = pillButton(app.archived ? "恢复" : "钉到桌面",
                        app.title + "，" + (app.archived ? "恢复到已安装列表" : "钉到桌面"),
                        colors.accentFill, colors.accent);
                if (app.archived) middle.setOnClickListener(view -> restore(app));
                else middle.setOnClickListener(view -> pin(this, app.id, app.title));
                actions.addView(middle, tabParams(true));
            }

            Button uninstall = pillButton("卸载", app.title + "，卸载应用",
                    colors.dangerFill, colors.danger);
            uninstall.setEnabled(!app.busy && app.revision >= 0);
            if (!uninstall.isEnabled()) uninstall.setAlpha(.45f);
            if (app.busy) uninstall.setContentDescription("应用使用中，关闭页面并刷新后才能卸载");
            uninstall.setOnClickListener(view -> ToolMenu.showUninstall(this, app.id, app.title, app.revision, this::loadApps));
            actions.addView(uninstall, tabParams(true));
        }

        LinearLayout.LayoutParams actionsParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsParams.topMargin = dp(10);
        card.addView(actions, actionsParams);

        LinearLayout.LayoutParams cardParams = params(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(10);
        card.setLayoutParams(cardParams);
        return card;
    }

    private void openApp(String appId) {
        if (!AppShortcut.valid(appId)) {
            showState("链接无效", "请使用规范的 phonehw://app/<应用 ID> 地址。", false);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(AppShortcut.address(appId)), this, PluginPage.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            // Finish only when acting as a shortcut trampoline; keep the launcher list on the back stack.
            if (content == null) finish();
        } catch (RuntimeException failure) {
            if (stateTitle == null) buildScreen();
            showState("无法打开应用", "请稍后重试。", true);
        }
    }

    private Button pillButton(String label, String description, int fillColor, int textColor) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setContentDescription(description);
        button.setTextSize(14);
        button.setTextColor(textColor);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setSingleLine(false);
        button.setPadding(dp(6), dp(6), dp(6), dp(6));
        button.setStateListAnimator(null);
        button.setBackground(ripple(shape(fillColor, Color.TRANSPARENT, dp(12))));
        return button;
    }

    private void restore(AppEntry app) {
        loader.execute(() -> {
            boolean restored;
            try {
                JSONObject result = AppStore.handle(getApplicationContext(),
                        new JSONObject().put("op", "archive").put("id", app.id)
                                .put("expectedRevision", app.revision).put("archived", false), null);
                restored = !result.getBoolean("archived");
            } catch (Exception stale) { restored = false; }
            String feedback = restored ? "已恢复到已安装列表" : "工具已变化，请重新选择";
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, feedback, Toast.LENGTH_SHORT).show();
                loadApps();
            });
        });
    }

    // A launcher can complete a pin after uninstall or even after a process restart.
    public static final class PinResult extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            String id = AppShortcut.parse(intent.getDataString());
            if (id == null) return;
            PendingResult pending = goAsync();
            Context app = context.getApplicationContext();
            new Thread(() -> {
                try { new AppStore(app, id).reconcileShortcut(); }
                catch (Exception failure) { android.util.Log.w("PhoneApps", "Pin sync failed", failure); }
                finally { pending.finish(); }
            }, "phonehw-pin-result").start();
        }
    }

    private static void reconcilePinned(Context context, Catalog catalog) {
        try {
            ShortcutManager manager = context.getSystemService(ShortcutManager.class);
            if (manager == null) return;
            for (ShortcutInfo pinned : manager.getPinnedShortcuts()) {
                if (!pinned.getId().startsWith("phonehw.")) continue;
                String id = pinned.getId().substring("phonehw.".length());
                if (!AppShortcut.valid(id)) continue;
                boolean installed = catalog.active.stream().anyMatch(a -> a.id.equals(id))
                        || catalog.archived.stream().anyMatch(a -> a.id.equals(id));
                if (pinned.isEnabled() != installed) new AppStore(context, id).reconcileShortcut();
            }
        } catch (Exception failure) {
            android.util.Log.w("PhoneApps", "Shortcut reconciliation postponed", failure);
        }
    }

    static void syncShortcut(Context context, String id, boolean installed) {
        try {
            ShortcutManager manager = context.getSystemService(ShortcutManager.class);
            if (manager == null) return;
            String key = new AppShortcut(id, null).key;
            for (ShortcutInfo pinned : manager.getPinnedShortcuts()) {
                if (!key.equals(pinned.getId()) || pinned.isEnabled() == installed) continue;
                if (installed) manager.enableShortcuts(List.of(key));
                else manager.disableShortcuts(List.of(key), "工具已卸载，请重新安装");
                return;
            }
        } catch (RuntimeException unavailable) {
            // Launcher failures must not roll back a committed local installation.
            android.util.Log.w("PhoneApps", "Unable to synchronize pinned shortcut", unavailable);
        }
    }

    static void pin(Activity activity, String id, String title) {
        if (!AppShortcut.valid(id)) return;
        new Thread(() -> {
            String feedback;
            try {
                feedback = requestPin(activity, id, title);
            } catch (Exception unavailable) {
                feedback = "无法添加快捷方式，请检查工具和桌面设置";
            }
            String message = feedback;
            activity.runOnUiThread(() -> {
                if (!activity.isDestroyed() && !activity.isFinishing())
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
            });
        }, "phonehw-pin").start();
    }

    private static String requestPin(Activity activity, String id, String title) throws Exception {
        ShortcutManager manager = activity.getSystemService(ShortcutManager.class);
        if (manager == null || !manager.isRequestPinShortcutSupported()) return "当前桌面不支持添加快捷方式";
        JSONObject app = AppStore.handle(activity.getApplicationContext(),
                new JSONObject().put("op", "status").put("id", id), null);
        if (!app.has("current")) return "工具已卸载，请刷新列表";
        if (app.optBoolean("archived")) return "工具已归档，请先恢复再添加到桌面";
        AppShortcut target = new AppShortcut(id, app.optString("title", title));
        ShortcutInfo shortcut = shortcutInfo(activity, target);
        for (ShortcutInfo pinned : manager.getPinnedShortcuts()) {
            if (pinned.getId().equals(target.key))
                return manager.updateShortcuts(List.of(shortcut))
                        ? "已有桌面快捷方式，已更新" : "已有快捷方式，暂时无法更新";
        }
        // The launcher can accept the request before the user confirms pinning.
        Intent result = new Intent(activity, PinResult.class).setData(Uri.parse(target.address));
        PendingIntent callback = PendingIntent.getBroadcast(activity, 0, result,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return manager.requestPinShortcut(shortcut, callback.getIntentSender())
                ? "已请求添加，请在桌面确认" : "桌面未接受添加请求";
    }

    private static ShortcutInfo shortcutInfo(Activity activity, AppShortcut target) {
        Intent launch = new Intent(Intent.ACTION_VIEW, Uri.parse(target.address), activity, PhoneApps.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Bitmap icon = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(icon);
        canvas.drawColor(Color.HSVToColor(new float[]{Math.floorMod(target.key.hashCode(), 360), .66f, .48f}));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(80);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(target.initial, 96, 96 - (paint.ascent() + paint.descent()) / 2, paint);
        return new ShortcutInfo.Builder(activity, target.key)
                .setActivity(new ComponentName(activity, PhoneApps.class))
                .setIntent(launch)
                .setShortLabel(target.label)
                .setIcon(Icon.createWithAdaptiveBitmap(icon))
                .build();
    }

    private TextView label(String value, int sizeSp, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(sizeSp);
        text.setTextColor(color);
        text.setLineSpacing(dp(2), 1.0f);
        return text;
    }

    private GradientDrawable shape(int color, int strokeColor, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        if (strokeColor != Color.TRANSPARENT) drawable.setStroke(dp(1), strokeColor);
        return drawable;
    }

    private RippleDrawable ripple(GradientDrawable background) {
        return new RippleDrawable(ColorStateList.valueOf(colors.ripple),
                background, shape(Color.WHITE, Color.TRANSPARENT, (int) background.getCornerRadius()));
    }

    private LinearLayout.LayoutParams params(int width, int height) {
        return new LinearLayout.LayoutParams(width, height);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }
}
