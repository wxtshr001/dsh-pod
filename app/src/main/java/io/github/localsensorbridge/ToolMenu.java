package io.github.localsensorbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** All management controls live outside the application's WebView. */
final class ToolMenu {
    static void attach(Activity host, FrameLayout root, Runnable open) {
        if (!ToolMenuSettings.floatingBallEnabled(host)) return;
        float density = host.getResources().getDisplayMetrics().density;
        int size = Math.round(44 * density);
        TextView chip = new TextView(host) {
            float offset, down;
            boolean moving;
            @Override public boolean performClick() {
                super.performClick();
                open.run();
                return true;
            }
            @Override public boolean onTouchEvent(MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        down = e.getRawY();
                        offset = getY() - down;
                        moving = false;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(e.getRawY() - down) > 6 * density) moving = true;
                        if (moving) setY(Math.max(0, Math.min(root.getHeight() - size, e.getRawY() + offset)));
                    }
                    case MotionEvent.ACTION_UP -> { if (!moving) performClick(); }
                }
                return true;
            }
        };
        chip.setContentDescription("工具菜单，问 AI、修改、添加桌面或管理版本");
        chip.setText("✦");
        chip.setGravity(Gravity.CENTER);
        chip.setTextColor(Color.WHITE);
        chip.setTextSize(21);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x80293b52);
        chip.setBackground(bg);
        chip.setClickable(true);
        chip.setFocusable(true);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size, Gravity.END | Gravity.CENTER_VERTICAL);
        params.setMarginEnd(Math.round(6 * density));
        root.addView(chip, params);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) chip.setTranslationY(0);
        });
    }

    private static boolean alive(Activity host) {
        return !host.isFinishing() && !host.isDestroyed();
    }

    private static boolean current(Activity host, int request) {
        return host instanceof PhoneApps apps ? apps.isCurrentDialog(request) : alive(host);
    }

    private static void present(Activity host, AlertDialog dialog) {
        if (host instanceof PhoneApps apps) apps.showManagementDialog(dialog);
        else if (alive(host)) dialog.show();
    }

    private static void toast(Activity host, String text) {
        Toast.makeText(host, text, Toast.LENGTH_SHORT).show();
    }

    static String formatBytes(long bytes) {
        if (bytes < 0) return "未知";
        if (bytes == 0) return "0 B";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.ROOT, kb < 10 ? "%.1f KB" : "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024.0) return String.format(Locale.ROOT, mb < 10 ? "%.2f MB" : "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    // Only resolving an activity inside our own APK. No cross-package visibility needed.
    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    static void draft(Activity host, String id, AppStore.Release release, boolean edit, String context) {
        if (!alive(host)) return;
        final String text;
        try {
            text = ToolDraft.build(id, release.version, release.snapshot.getLong("revision"), edit, context);
        } catch (Exception e) {
            toast(host, "无法读取工具版本");
            return;
        }
        // Target only this DSH side build. A standalone bridge has no DSH share receiver.
        Intent share = new Intent(Intent.ACTION_SEND).setPackage(host.getPackageName())
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        AlertDialog.Builder preview = new AlertDialog.Builder(host)
                .setTitle(edit ? "让 AI 修改 · 草稿预览" : "问 AI · 草稿预览")
                .setMessage(text)
                .setNegativeButton("取消", null)
                .setNeutralButton("复制草稿", (dialog, which) -> {
                    host.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("PhoneHW", text));
                    toast(host, "已复制草稿");
                });
        android.content.ComponentName receiver = share.resolveActivity(host.getPackageManager());
        if (receiver != null && host.getPackageName().equals(receiver.getPackageName())) {
            preview.setPositiveButton("带到 DSH 新对话", (dialog, which) -> {
                try { host.startActivity(share.setComponent(receiver)); }
                catch (RuntimeException unavailable) { toast(host, "无法打开 DSH，请复制草稿"); }
            });
        }
        preview.show();
    }

    /** Version & grant recovery menu used inside an active PluginPage. */
    static void show(Activity host, String id, String title, Runnable refresh) {
        showMenu(host, id, title, -1, refresh);
    }

    /** Full lifecycle management menu used from PhoneApps ("我的应用"). */
    static void showManage(PhoneApps host, String id, String title, long expectedRevision, Runnable refresh) {
        if (expectedRevision >= 0) showMenu(host, id, title, expectedRevision, refresh);
    }

    private static JSONObject loadState(Context app, String id, long expectedRevision) throws Exception {
        JSONObject state;
        try {
            state = AppStore.handle(app, new JSONObject().put("op", "status").put("id", id), null);
        } catch (Exception damaged) {
            state = new AppStore(app, id).recovery();
        }
        // Never upgrade a stale card's consent to a newer installation of the same ID.
        if (expectedRevision >= 0 && state.getLong("revision") != expectedRevision)
            throw new IllegalStateException("revision_conflict");
        return state;
    }

    private static void showMenu(Activity host, String id, String title, long expectedRevision, Runnable refresh) {
        boolean fullLifecycle = host instanceof PhoneApps;
        int request = host instanceof PhoneApps apps ? apps.beginDialog() : 0;
        new Thread(() -> {
            try {
                Context app = host.getApplicationContext();
                AppStore store = new AppStore(app, id);
                JSONObject state = loadState(app, id, expectedRevision);
                String name = state.optString("title", title);
                String current = state.getString("current");
                long revision = state.getLong("revision");
                boolean archived = state.optBoolean("archived");
                boolean busy = state.optBoolean("busy");
                long reclaimableCount = state.optLong("reclaimableVersions") + state.optLong("reclaimableImports");
                long reclaimableBytes = state.optLong("reclaimableBytes");
                long storageBytes = state.optLong("storageBytes");
                List<String> versions = new ArrayList<>();
                JSONObject versionMap = state.optJSONObject("versions");
                if (versionMap != null) {
                    versionMap.keys().forEachRemaining(v -> {
                        if (!v.equals(current)) versions.add(v);
                    });
                }
                Collections.sort(versions);
                String previous = state.optString("previous");
                if (versions.remove(previous)) versions.add(0, previous);

                List<String> labels = new ArrayList<>();
                List<Runnable> actions = new ArrayList<>();

                if (fullLifecycle) {
                    labels.add(archived ? "恢复到已安装列表" : "归档（隐藏列表，保留数据）");
                    actions.add(() -> toggleArchive(host, id, revision, !archived, refresh));
                    if (!busy && reclaimableCount > 0) {
                        labels.add("清理旧版本与快照（" + reclaimableCount + " 项，约 "
                                + formatBytes(reclaimableBytes) + "）");
                        actions.add(() -> confirmGc(host, id, revision, reclaimableCount, reclaimableBytes, refresh));
                    }
                }
                labels.add("撤销全部 AI 动作授权");
                actions.add(() -> confirm(host, store, id, revision, null, refresh));
                for (String v : versions) {
                    labels.add("切换到历史版本 " + v);
                    actions.add(() -> confirm(host, store, id, revision, v, refresh));
                }
                if (fullLifecycle && !busy) {
                    labels.add("卸载应用…");
                    actions.add(() -> showUninstall(host, id, name, revision, refresh));
                }

                String dialogTitle = name + " · v" + current
                        + (busy ? " · 使用中" : "")
                        + (storageBytes > 0 ? "（" + formatBytes(storageBytes) + "）" : "");
                host.runOnUiThread(() -> {
                    if (!current(host, request)) return;
                    present(host, new AlertDialog.Builder(host).setTitle(dialogTitle)
                            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                                if (current(host, request)) actions.get(which).run();
                            })
                            .setNegativeButton("关闭", null).create());
                });
            } catch (Exception failure) {
                host.runOnUiThread(() -> {
                    if (!current(host, request)) return;
                    toast(host, "应用状态已变化或无法读取，请重新选择");
                    refresh.run();
                });
            }
        }, "phonehw-recovery").start();
    }

    private static void toggleArchive(Activity host, String id, long revision, boolean archive, Runnable refresh) {
        new Thread(() -> {
            String message;
            try {
                JSONObject result = AppStore.handle(host.getApplicationContext(),
                        new JSONObject().put("op", "archive").put("id", id)
                                .put("expectedRevision", revision).put("archived", archive), null);
                message = result.optBoolean("archived") == archive
                        ? (archive ? "已归档，可从「已归档」恢复" : "已恢复到已安装列表")
                        : "应用状态已变化，请刷新后重试";
            } catch (Exception failure) {
                message = "操作未完成，请刷新后核对";
            }
            String feedback = message;
            host.runOnUiThread(() -> {
                if (!alive(host)) return;
                toast(host, feedback);
                refresh.run();
            });
        }, "phonehw-archive").start();
    }

    private static void confirmGc(Activity host, String id, long revision, long count, long bytes, Runnable refresh) {
        if (!alive(host)) return;
        present(host, new AlertDialog.Builder(host)
                .setTitle("清理旧版本与快照")
                .setMessage("将删除「" + id + "」不再使用的 " + count + " 项历史版本/导入快照，预计释放 "
                        + formatBytes(bytes) + "。\n\n保留当前版本、上一回滚版本和用户数据，Ubuntu 源码不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清理", (dialog, which) -> new Thread(() -> {
                    String message;
                    try {
                        JSONObject result = AppStore.handle(host.getApplicationContext(),
                                new JSONObject().put("op", "gc").put("id", id)
                                        .put("expectedRevision", revision).put("apply", true), null);
                        int removed = result.getJSONArray("versions").length()
                                + result.getJSONArray("imports").length();
                        long freed = result.optLong("reclaimedBytes");
                        message = removed > 0
                                ? "已清理 " + removed + " 项，约释放 " + formatBytes(freed)
                                : "没有可清理的历史版本";
                    } catch (Exception failure) {
                        message = "清理未完成，请刷新后重试";
                    }
                    String feedback = message;
                    host.runOnUiThread(() -> {
                        if (!alive(host)) return;
                        toast(host, feedback);
                        refresh.run();
                    });
                }, "phonehw-gc").start())
                .create());
    }

    static void showUninstall(Activity host, String id, String title, long expectedRevision, Runnable refresh) {
        if (!(host instanceof PhoneApps apps) || expectedRevision < 0) return;
        int request = apps.beginDialog();
        new Thread(() -> {
            try {
                Context app = host.getApplicationContext();
                JSONObject state = loadState(app, id, expectedRevision);
                if (state.optBoolean("busy")) {
                    host.runOnUiThread(() -> {
                        if (!apps.isCurrentDialog(request)) return;
                        toast(host, "应用正在运行，请先关闭页面后再卸载");
                        refresh.run();
                    });
                    return;
                }
                String current = state.getString("current");
                long revision = state.getLong("revision");
                long totalBytes = state.optLong("storageBytes", -1);
                long codeBytes = state.optLong("codeBytes", -1);
                long dataBytes = state.optLong("dataBytes", -1);
                host.runOnUiThread(() -> {
                    if (apps.isCurrentDialog(request)) presentUninstallDialog(
                            apps, request, id, state.optString("title", title), current, revision,
                            totalBytes, codeBytes, dataBytes, refresh);
                });
            } catch (Exception failure) {
                host.runOnUiThread(() -> {
                    if (!apps.isCurrentDialog(request)) return;
                    toast(host, "应用状态已变化或无法读取，请重新选择");
                    refresh.run();
                });
            }
        }, "phonehw-uninstall-info").start();
    }

    private static void presentUninstallDialog(PhoneApps host, int request, String id, String title, String version,
                                               long revision, long totalBytes, long codeBytes, long dataBytes,
                                               Runnable refresh) {
        if (!alive(host)) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(host);
        Context dialogContext = builder.getContext();
        float density = dialogContext.getResources().getDisplayMetrics().density;
        int padH = Math.round(22 * density);
        int padV = Math.round(14 * density);

        ScrollView scroll = new ScrollView(dialogContext);
        LinearLayout body = new LinearLayout(dialogContext);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(padH, padV, padH, Math.round(6 * density));
        scroll.addView(body);

        StringBuilder summary = new StringBuilder();
        summary.append(title).append("  ·  v").append(version);
        if (!title.equals(id)) summary.append("\n").append(id);
        if (totalBytes > 0) {
            summary.append("\n本机占用约 ").append(formatBytes(totalBytes))
                    .append("（程序 ").append(formatBytes(codeBytes))
                    .append(" · 数据 ").append(formatBytes(dataBytes)).append("）");
        }
        summary.append("\n\n移除所有版本、授权和诊断日志，并请求桌面停用快捷方式。")
                .append("\n\n默认保留数据、导入文件和文档，重装同一应用可继续使用。")
                .append("\nUbuntu 源码和独立插件保留。旧入口可在插件管理中移除。");

        TextView detail = new TextView(dialogContext);
        detail.setText(summary.toString());
        detail.setTextSize(14);
        detail.setLineSpacing(Math.round(3 * density), 1.0f);
        body.addView(detail);

        CheckBox wipeData = new CheckBox(dialogContext);
        wipeData.setText("同时永久清除本机数据、导入文件与文档，不可撤销"
                + (dataBytes > 0 ? "（约 " + formatBytes(dataBytes) + "）" : ""));
        wipeData.setTextSize(14);
        LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        checkParams.topMargin = Math.round(14 * density);
        body.addView(wipeData, checkParams);

        AlertDialog dialog = builder
                .setTitle("卸载应用")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("卸载", (d, which) -> {
                    if (host.isCurrentDialog(request))
                        executeUninstall(host, id, version, revision, wipeData.isChecked(), refresh);
                })
                .create();
        host.showManagementDialog(dialog);

        Button positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (positive != null) {
            wipeData.setOnCheckedChangeListener((btn, checked) ->
                    positive.setText(checked ? "卸载并清除数据" : "卸载"));
        }
    }

    private static void executeUninstall(Activity host, String id, String version, long revision,
                                         boolean clearData, Runnable refresh) {
        new Thread(() -> {
            String message;
            try {
                JSONObject req = new JSONObject().put("op", "uninstall").put("id", id)
                        .put("version", version).put("expectedRevision", revision)
                        .put("confirm", id).put("clearData", clearData);
                JSONObject result = AppStore.handle(host.getApplicationContext(), req, null);
                long freed = result.optLong("freedBytes");
                if (result.optBoolean("cleared")) {
                    message = "已卸载并清除本机数据，约释放 " + formatBytes(freed);
                } else {
                    message = "已卸载，约释放 " + formatBytes(freed) + "（数据可在「保留数据」清除）";
                }
            } catch (SensorServer.ApiException failure) {
                String code = failure.getMessage();
                if ("app_busy".equals(code) || "activation_busy".equals(code))
                    message = "应用正在运行，请关闭后再卸载";
                else if ("revision_conflict".equals(code))
                    message = "应用状态已变化，请刷新后重试";
                else
                    message = "卸载未完成，请刷新后核对";
            } catch (Exception failure) {
                message = "卸载未完成，请刷新后核对";
            }
            String feedback = message;
            host.runOnUiThread(() -> {
                if (!alive(host)) return;
                toast(host, feedback);
                refresh.run();
            });
        }, "phonehw-uninstall").start();
    }

    static void confirmClearData(PhoneApps host, String id, long revision, long dataBytes, Runnable refresh) {
        if (!alive(host) || revision < 0) return;
        int request = host.beginDialog();
        String sizeNote = dataBytes > 0 ? "（约 " + formatBytes(dataBytes) + "）" : "";
        host.showManagementDialog(new AlertDialog.Builder(host)
                .setTitle("彻底清除保留数据")
                .setMessage("将永久删除「" + id + "」保留的本机数据、导入快照与文档" + sizeNote
                        + "，无法撤销。\n\nUbuntu 侧源码工程不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清除", (dialog, which) -> {
                    if (!host.isCurrentDialog(request)) return;
                    new Thread(() -> {
                        String message;
                        try {
                            JSONObject result = AppStore.handle(host.getApplicationContext(),
                                    new JSONObject().put("op", "clearData").put("id", id)
                                            .put("expectedRevision", revision).put("confirm", id), null);
                            long freed = result.optLong("freedBytes");
                            message = result.optBoolean("cleared")
                                    ? "已彻底清除本机数据，约释放 " + formatBytes(freed)
                                    : "状态已变化，请刷新后核对";
                        } catch (Exception failure) {
                            message = "清除未完成，请刷新后核对";
                        }
                        String feedback = message;
                        host.runOnUiThread(() -> {
                            if (!alive(host)) return;
                            toast(host, feedback);
                            refresh.run();
                        });
                    }, "phonehw-clear").start();
                }).create());
    }

    private static void confirm(Activity host, AppStore store, String id, long revision, String version, Runnable refresh) {
        boolean revoke = version == null;
        present(host, new AlertDialog.Builder(host).setTitle(id)
                .setMessage(revoke ? "撤销此工具的全部 AI 动作授权？已经开始的操作不会被取消。"
                        : "试启动 " + version + "？通过检查后再切换，保留数据。需要重新授权动作。")
                .setNegativeButton("取消", null)
                .setPositiveButton(revoke ? "撤销" : "试启动", (dialog, which) -> new Thread(() -> {
                    try {
                        if (revoke) store.revokeAll(revision);
                        else {
                            Context app = host.getApplicationContext();
                            AppStore.handle(app, new JSONObject().put("op", "rollback").put("id", id)
                                    .put("version", version).put("expectedRevision", revision), new PluginRunner(app));
                        }
                        host.runOnUiThread(() -> {
                            if (!alive(host)) return;
                            toast(host, revoke ? "已撤销动作授权" : "已切换到 " + version);
                            refresh.run();
                        });
                    } catch (Exception failure) {
                        host.runOnUiThread(() -> { if (alive(host)) toast(host, "操作未完成，请刷新后核对当前版本"); });
                    }
                }, "phonehw-recover").start()).create());
    }
}
