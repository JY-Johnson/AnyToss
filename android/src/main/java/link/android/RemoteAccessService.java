package link.android;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Zero-ADB native Android accessibility engine for human remote control and AI Agent automation.
 * Idle at rest; only executes commands explicitly authorized over an authenticated mTLS LiveSession. */
public final class RemoteAccessService extends AccessibilityService {
    private static volatile RemoteAccessService instance;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AnyToss-AccessWorker");
        t.setDaemon(true);
        return t;
    });

    private static final int MAX_NODES = 160;
    private volatile List<Rect> lastBounds = List.of();
    private volatile List<String> lastTexts = List.of();

    public static boolean isRunning() {
        return instance != null;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // Pull-based: never stream background events unless explicitly queried.
    }

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static void execute(Context context, JsonObject cmd, Consumer<JsonObject> reply) {
        String id = str(cmd, "id");
        String action = str(cmd, "action");
        try {
            if ("listApps".equals(action)) {
                WORKER.execute(() -> reply.accept(listApps(context, id)));
                return;
            }
            if ("launchApp".equals(action)) {
                WORKER.execute(() -> reply.accept(launchApp(context, id, str(cmd, "package"), str(cmd, "query"))));
                return;
            }
            RemoteAccessService svc = instance;
            if (svc == null) {
                reply.accept(err(id, action, "手机尚未开启随传无障碍服务，请在手机「设置 → Android 存储与通知 → 无障碍控机与自动化」开启"));
                return;
            }
            switch (action) {
                case "status" -> {
                    DisplayMetrics dm = svc.getResources().getDisplayMetrics();
                    JsonObject data = new JsonObject();
                    data.addProperty("accessibility", true);
                    data.addProperty("sdk", Build.VERSION.SDK_INT);
                    data.addProperty("screenW", dm.widthPixels);
                    data.addProperty("screenH", dm.heightPixels);
                    AccessibilityNodeInfo root = svc.getRootInActiveWindow();
                    data.addProperty("package", root != null && root.getPackageName() != null ? root.getPackageName().toString() : "");
                    reply.accept(ok(id, action, data));
                }
                case "uiTree" -> WORKER.execute(() -> reply.accept(svc.dumpUiTree(id)));
                case "screenshot" -> svc.captureScreenshot(id, cmd, reply);
                case "tap" -> svc.performTap(id, action, cmd, 65, reply);
                case "longPress" -> svc.performTap(id, action, cmd, Math.max(400, Math.min(2500, numInt(cmd, "ms", 650))), reply);
                case "swipe" -> svc.performSwipe(id, cmd, reply);
                case "tapNode" -> WORKER.execute(() -> svc.performTapNode(id, cmd, reply));
                case "setText" -> WORKER.execute(() -> reply.accept(svc.performSetText(id, cmd)));
                case "global" -> reply.accept(svc.performGlobal(id, str(cmd, "key")));
                default -> reply.accept(err(id, action, "未知控机指令：" + action));
            }
        } catch (Throwable t) {
            reply.accept(err(id, action, "参数或执行无效：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage())));
        }
    }

    private JsonObject dumpUiTree(String id) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        DisplayMetrics dm = getResources().getDisplayMetrics();
        if (root == null) return err(id, "uiTree", "当前窗口不可读取（可能处于锁屏或受保护界面）");
        JsonArray nodes = new JsonArray();
        List<Rect> boundsSnap = new ArrayList<>();
        List<String> textSnap = new ArrayList<>();
        collect(root, nodes, boundsSnap, textSnap, dm.widthPixels, dm.heightPixels, 0);
        lastBounds = boundsSnap;
        lastTexts = textSnap;
        JsonObject data = new JsonObject();
        data.addProperty("package", root.getPackageName() == null ? "" : root.getPackageName().toString());
        data.addProperty("screenW", dm.widthPixels);
        data.addProperty("screenH", dm.heightPixels);
        data.addProperty("count", nodes.size());
        data.add("nodes", nodes);
        return ok(id, "uiTree", data);
    }

    private void collect(AccessibilityNodeInfo node, JsonArray out, List<Rect> boundsSnap, List<String> textSnap,
                         int sw, int sh, int depth) {
        if (node == null || out.size() >= MAX_NODES || depth > 28) return;
        if (!node.isVisibleToUser()) return;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        boolean validBounds = r.width() > 2 && r.height() > 2 && r.right > 0 && r.bottom > 0 && r.left < sw && r.top < sh;
        String text = node.getText() == null ? "" : node.getText().toString().trim();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        String rid = node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName();
        int slash = rid.indexOf('/');
        if (slash >= 0) rid = rid.substring(slash + 1);
        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
        int dot = cls.lastIndexOf('.');
        if (dot >= 0) cls = cls.substring(dot + 1);
        boolean interesting = validBounds && (node.isClickable() || node.isEditable() || node.isCheckable()
                || node.isScrollable() || !text.isEmpty() || !desc.isEmpty());
        if (interesting) {
            int idx = out.size();
            JsonObject o = new JsonObject();
            o.addProperty("i", idx);
            if (!text.isEmpty()) o.addProperty("text", trimLen(text, 120));
            if (!desc.isEmpty()) o.addProperty("desc", trimLen(desc, 120));
            if (!rid.isEmpty()) o.addProperty("id", trimLen(rid, 64));
            o.addProperty("cls", cls);
            JsonArray b = new JsonArray();
            b.add(Math.max(0, r.left)); b.add(Math.max(0, r.top));
            b.add(Math.min(sw, r.right)); b.add(Math.min(sh, r.bottom));
            o.add("bounds", b);
            if (node.isClickable()) o.addProperty("click", true);
            if (node.isEditable()) o.addProperty("edit", true);
            if (node.isScrollable()) o.addProperty("scroll", true);
            if (node.isFocused()) o.addProperty("focus", true);
            if (node.isCheckable()) o.addProperty("checked", node.isChecked());
            out.add(o);
            boundsSnap.add(new Rect(r));
            textSnap.add(!text.isEmpty() ? text : desc);
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && out.size() < MAX_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) collect(child, out, boundsSnap, textSnap, sw, sh, depth + 1);
        }
    }

    private void captureScreenshot(String id, JsonObject cmd, Consumer<JsonObject> reply) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            reply.accept(err(id, "screenshot", "免调试截屏需要 Android 11 及以上版本"));
            return;
        }
        int maxW = Math.max(240, Math.min(1080, numInt(cmd, "maxWidth", 600)));
        int quality = Math.max(35, Math.min(90, numInt(cmd, "quality", 68)));
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, WORKER, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    Bitmap raw = null, scaled = null;
                    try {
                        raw = Bitmap.wrapHardwareBuffer(result.getHardwareBuffer(), result.getColorSpace());
                        result.getHardwareBuffer().close();
                        if (raw == null) {
                            reply.accept(err(id, "screenshot", "无法读取屏幕帧"));
                            return;
                        }
                        Bitmap soft = raw.copy(Bitmap.Config.ARGB_8888, false);
                        int origW = soft.getWidth(), origH = soft.getHeight();
                        Bitmap target = soft;
                        if (origW > maxW) {
                            int nh = Math.max(1, Math.round((float) origH * maxW / origW));
                            scaled = Bitmap.createScaledBitmap(soft, maxW, nh, true);
                            target = scaled;
                        }
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        target.compress(Bitmap.CompressFormat.JPEG, quality, baos);
                        byte[] jpg = baos.toByteArray();
                        soft.recycle();
                        JsonObject data = new JsonObject();
                        data.addProperty("mime", "image/jpeg");
                        data.addProperty("width", target.getWidth());
                        data.addProperty("height", target.getHeight());
                        data.addProperty("screenW", origW);
                        data.addProperty("screenH", origH);
                        data.addProperty("bytes", jpg.length);
                        data.addProperty("base64", Base64.encodeToString(jpg, Base64.NO_WRAP));
                        reply.accept(ok(id, "screenshot", data));
                    } catch (Throwable t) {
                        reply.accept(err(id, "screenshot", "截屏编码失败：" + t.getMessage()));
                    } finally {
                        if (scaled != null) scaled.recycle();
                        if (raw != null) raw.recycle();
                    }
                }

                @Override public void onFailure(int errorCode) {
                    String hint = errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                            ? "截屏过于频繁，请间隔 1 秒后重试"
                            : "截屏失败（代码 " + errorCode + "，可能处于受保护或息屏界面）";
                    reply.accept(err(id, "screenshot", hint));
                }
            });
        } catch (Throwable t) {
            reply.accept(err(id, "screenshot", "截屏不可用：" + t.getMessage()));
        }
    }

    private float resolveCoord(double v, int max) {
        if (v >= 0.0 && v <= 1.0) return (float) (v * max);
        return (float) Math.max(1.0, Math.min(max - 1.0, v));
    }

    private void performTap(String id, String action, JsonObject cmd, int durationMs, Consumer<JsonObject> reply) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Double vx = numDouble(cmd, "x"), vy = numDouble(cmd, "y");
        if (vx == null || vy == null) {
            reply.accept(err(id, action, "坐标参数 x / y 必须是有效数字"));
            return;
        }
        float x = resolveCoord(vx, dm.widthPixels);
        float y = resolveCoord(vy, dm.heightPixels);
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, durationMs)).build();
        dispatchAndReply(id, action, g, x, y, reply);
    }

    private void performSwipe(String id, JsonObject cmd, Consumer<JsonObject> reply) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Double vx1 = numDouble(cmd, "x1"), vy1 = numDouble(cmd, "y1");
        Double vx2 = numDouble(cmd, "x2"), vy2 = numDouble(cmd, "y2");
        if (vx1 == null || vy1 == null || vx2 == null || vy2 == null) {
            reply.accept(err(id, "swipe", "滑动参数 x1/y1/x2/y2 必须是有效数字"));
            return;
        }
        float x1 = resolveCoord(vx1, dm.widthPixels);
        float y1 = resolveCoord(vy1, dm.heightPixels);
        float x2 = resolveCoord(vx2, dm.widthPixels);
        float y2 = resolveCoord(vy2, dm.heightPixels);
        int ms = Math.max(80, Math.min(2000, numInt(cmd, "ms", 260)));
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build();
        dispatchAndReply(id, "swipe", g, x2, y2, reply);
    }

    private void performTapNode(String id, JsonObject cmd, Consumer<JsonObject> reply) {
        Rect target = null;
        Integer idx = numIntOpt(cmd, "index");
        if (idx != null) {
            List<Rect> snap = lastBounds;
            if (idx >= 0 && idx < snap.size()) target = snap.get(idx);
        }
        if (target == null && cmd.has("text")) {
            String wanted = str(cmd, "text");
            if (!wanted.isEmpty()) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) {
                    AccessibilityNodeInfo match = findNodeByText(root, wanted);
                    if (match != null) {
                        AccessibilityNodeInfo clickTarget = match;
                        while (clickTarget != null && !clickTarget.isClickable()) clickTarget = clickTarget.getParent();
                        if (clickTarget != null && clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            JsonObject d = new JsonObject();
                            d.addProperty("matched", wanted);
                            d.addProperty("method", "nodeClick");
                            reply.accept(ok(id, "tapNode", d));
                            return;
                        }
                        Rect r = new Rect();
                        match.getBoundsInScreen(r);
                        if (r.width() > 0 && r.height() > 0) target = r;
                    }
                }
            }
        }
        if (target == null) {
            reply.accept(err(id, "tapNode", "未找到目标控件，请先刷新 UI 树"));
            return;
        }
        float cx = target.exactCenterX(), cy = target.exactCenterY();
        Path p = new Path();
        p.moveTo(cx, cy);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 65)).build();
        dispatchAndReply(id, "tapNode", g, cx, cy, reply);
    }

    private AccessibilityNodeInfo findNodeByText(AccessibilityNodeInfo node, String wanted) {
        if (node == null) return null;
        if (node.isVisibleToUser()) {
            CharSequence t = node.getText(), d = node.getContentDescription();
            if ((t != null && t.toString().contains(wanted)) || (d != null && d.toString().contains(wanted)))
                return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findNodeByText(node.getChild(i), wanted);
            if (found != null) return found;
        }
        return null;
    }

    private JsonObject performSetText(String id, JsonObject cmd) {
        String text = str(cmd, "text");
        if (text.length() > 8192) return err(id, "setText", "输入文字超过 8192 字符上限");
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return err(id, "setText", "无法读取当前窗口");
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) target = findFirstEditable(root);
        if (target == null) return err(id, "setText", "当前界面未找到可编辑输入框，请先点击输入框");
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean success = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (!success) return err(id, "setText", "该输入框不支持直接写入文字");
        JsonObject d = new JsonObject();
        d.addProperty("length", text.length());
        return ok(id, "setText", d);
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null || !node.isVisibleToUser()) return null;
        if (node.isEditable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findFirstEditable(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }

    private JsonObject performGlobal(String id, String key) {
        int code = switch (key.toLowerCase(Locale.ROOT)) {
            case "back" -> GLOBAL_ACTION_BACK;
            case "home" -> GLOBAL_ACTION_HOME;
            case "recents" -> GLOBAL_ACTION_RECENTS;
            case "notifications" -> GLOBAL_ACTION_NOTIFICATIONS;
            case "quicksettings" -> GLOBAL_ACTION_QUICK_SETTINGS;
            case "lock" -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? GLOBAL_ACTION_LOCK_SCREEN : -1;
            default -> -1;
        };
        if (code < 0) return err(id, "global", "不支持的全局按键：" + key);
        boolean done = performGlobalAction(code);
        if (!done) return err(id, "global", "全局按键执行失败：" + key);
        JsonObject d = new JsonObject();
        d.addProperty("key", key);
        return ok(id, "global", d);
    }

    private void dispatchAndReply(String id, String action, GestureDescription g, float x, float y, Consumer<JsonObject> reply) {
        boolean accepted = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gestureDescription) {
                JsonObject d = new JsonObject();
                d.addProperty("x", Math.round(x));
                d.addProperty("y", Math.round(y));
                reply.accept(ok(id, action, d));
            }
            @Override public void onCancelled(GestureDescription gestureDescription) {
                reply.accept(err(id, action, "手势被系统取消"));
            }
        }, null);
        if (!accepted) reply.accept(err(id, action, "系统拒绝执行手势"));
    }

    private static JsonObject listApps(Context ctx, String id) {
        PackageManager pm = ctx.getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(query, 0);
        list.sort(Comparator.comparing(ri -> String.valueOf(ri.loadLabel(pm)).toLowerCase(Locale.ROOT)));
        JsonArray arr = new JsonArray();
        for (ResolveInfo ri : list) {
            if (arr.size() >= 120) break;
            JsonObject o = new JsonObject();
            o.addProperty("name", String.valueOf(ri.loadLabel(pm)));
            o.addProperty("package", ri.activityInfo.packageName);
            arr.add(o);
        }
        JsonObject d = new JsonObject();
        d.add("apps", arr);
        d.addProperty("count", arr.size());
        return ok(id, "listApps", d);
    }

    private static JsonObject launchApp(Context ctx, String id, String pkg, String query) {
        PackageManager pm = ctx.getPackageManager();
        String targetPkg = pkg;
        if (targetPkg.isEmpty() && !query.isEmpty()) {
            String q = query.toLowerCase(Locale.ROOT);
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
                String label = String.valueOf(ri.loadLabel(pm)).toLowerCase(Locale.ROOT);
                String p = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
                if (label.contains(q) || p.contains(q)) {
                    targetPkg = ri.activityInfo.packageName;
                    break;
                }
            }
        }
        if (targetPkg.isEmpty()) return err(id, "launchApp", "未找到匹配的应用");
        Intent launch = pm.getLaunchIntentForPackage(targetPkg);
        if (launch == null) return err(id, "launchApp", "无法启动应用：" + targetPkg);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(launch);
            JsonObject d = new JsonObject();
            d.addProperty("package", targetPkg);
            return ok(id, "launchApp", d);
        } catch (Throwable t) {
            return err(id, "launchApp", "启动应用失败：" + t.getMessage());
        }
    }

    private static String str(JsonObject o, String k) {
        if (o == null || !o.has(k) || !o.get(k).isJsonPrimitive()) return "";
        return o.get(k).getAsString();
    }

    private static Double numDouble(JsonObject o, String k) {
        if (o == null || !o.has(k) || !o.get(k).isJsonPrimitive() || !o.get(k).getAsJsonPrimitive().isNumber()) return null;
        double v = o.get(k).getAsDouble();
        return Double.isFinite(v) ? v : null;
    }

    private static Integer numIntOpt(JsonObject o, String k) {
        Double v = numDouble(o, k);
        return v == null ? null : (int) Math.round(v);
    }

    private static int numInt(JsonObject o, String k, int def) {
        Integer v = numIntOpt(o, k);
        return v == null ? def : v;
    }

    private static String trimLen(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static JsonObject ok(String id, String action, JsonObject data) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "phoneResult");
        r.addProperty("id", id);
        r.addProperty("action", action);
        r.addProperty("ok", true);
        r.add("data", data);
        return r;
    }

    private static JsonObject err(String id, String action, String message) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "phoneResult");
        r.addProperty("id", id);
        r.addProperty("action", action);
        r.addProperty("ok", false);
        r.addProperty("error", message);
        return r;
    }
}
