package com.ai.assistance.shower;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.util.SparseLongArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Reads the controls of a display through one UiAutomation connection kept open between calls,
 * instead of starting `uiautomator dump` (seconds) each time. The connection is released after a
 * few idle seconds, because the system allows only one and other tools may need it.
 */
final class UiTree {
    private static final long IDLE_RELEASE_MS = 5_000L;
    private static final int MAX_DEPTH = 80;
    private static final int MAX_NODES = 4000;

    private static final Object lock = new Object();
    /** The connection new calls get; null when there is none (or it failed). */
    private static UiAutomation automation;
    /** Calls using each connection right now. A connection is closed only once nobody uses it. */
    private static final IdentityHashMap<UiAutomation, Integer> users = new IdentityHashMap<>();
    /** The looper thread of each open connection. */
    private static final IdentityHashMap<UiAutomation, HandlerThread> threads = new IdentityHashMap<>();
    /**
     * Connections that may still be registered with the system (disconnecting one failed). The
     * system allows a single one, so they are disconnected again before connecting anew.
     */
    private static final List<UiAutomation> stale = new ArrayList<>();
    private static long lastUse;
    private static long connectedAt;
    private static Thread releaser;
    private static Method eventDisplayId;
    /** Uptime of the latest accessibility event per display. */
    private static final SparseLongArray lastEvent = new SparseLongArray();

    private UiTree() {
    }

    /** The display's active window as uiautomator XML (empty with no window), or null when it cannot be read. */
    static String dump(int displayId) {
        if (Build.VERSION.SDK_INT < 30) return null;
        UiAutomation held = null;
        try {
            UiAutomation ua = held = acquire();
            AccessibilityNodeInfo root = null;
            // Right after connecting, the window list may still be empty for a moment.
            long until = SystemClock.uptimeMillis() + 1_500L;
            while (root == null) {
                root = root(ua, displayId);
                if (root != null || SystemClock.uptimeMillis() > until) break;
                SystemClock.sleep(60L);
            }
            StringBuilder out = new StringBuilder(64 * 1024);
            out.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">");
            int[] count = {0};
            // No window: an empty tree, said as such (null would send the caller to a second UI connection).
            if (root != null) node(out, root, 0, 0, count);
            out.append("</hierarchy>");
            return out.toString();
        } catch (Throwable t) {
            Main.logToFile("UiTree.dump failed on display " + displayId + ": " + t, t);
            invalidate(held);
            return null;
        } finally {
            if (held != null) done(held);
        }
    }

    /**
     * Waits until the app on [displayId] stops changing: quiet for [quietMs] after a change, or no
     * change at all within [noChangeMs]; at most [timeoutMs]. Returns the milliseconds waited, -1 when
     * still changing at the timeout, -2 when changes cannot be watched here.
     */
    static int waitForSettle(int displayId, int quietMs, int noChangeMs, int timeoutMs) {
        if (Build.VERSION.SDK_INT < 30) return -2;
        long start = SystemClock.uptimeMillis();
        UiAutomation held = null;
        try {
            held = acquire();
            if (eventDisplayId == null) return -2;
            // An event a moment before this call still belongs to the input that was just sent.
            long since = start - 80L;
            while (true) {
                long now = SystemClock.uptimeMillis();
                long last;
                synchronized (lastEvent) {
                    last = lastEvent.get(displayId, 0L);
                }
                if (last < since) {
                    if (now - start >= noChangeMs) return (int) (now - start);
                } else if (now - last >= quietMs) {
                    return (int) (now - start);
                }
                if (now - start >= timeoutMs) return -1;
                touch();
                SystemClock.sleep(16L);
            }
        } catch (Throwable t) {
            Main.logToFile("UiTree.waitForSettle failed on display " + displayId + ": " + t, t);
            invalidate(held);
            return -2;
        } finally {
            if (held != null) done(held);
        }
    }

    private static void touch() {
        synchronized (lock) {
            lastUse = SystemClock.uptimeMillis();
        }
    }

    /** A web page builds its controls only once someone asks for them, so its field is looked for this long. */
    private static final long WEB_FIELD_MS = 900L;
    /** Anything else has its focus right away, or a moment after the tap. */
    private static final long FIELD_MS = 200L;
    /** Going through the controls for the field ends this long after the window was found, however slow the app answers. */
    private static final long WALK_MS = 2_500L;

    /** What has the input focus of a display. */
    private static final class Focus {
        /** The text field; null when none could be found. */
        AccessibilityNodeInfo field;
        /** A web page has it: it may be in a field that does not show here. */
        boolean page;
        /** The window went, or another came up, while the field was waited for: what was to go in was not meant for that one. */
        boolean moved;
        /** Controls still to be asked for at most, and until when. */
        private int left = MAX_NODES;
        private long until;
    }

    /**
     * Finds the text field with the cursor on [displayId]. Asked which control has the focus, web
     * engines (all but the newest Chromium) answer with the whole page, but the page's own controls
     * do say which of them has it, so they are gone through. [wait]: a field that is not there yet is
     * waited for a moment, in the same window; else it is looked for once.
     */
    private static Focus focus(UiAutomation ua, int displayId, boolean wait) {
        long start = SystemClock.uptimeMillis();
        long seen = 0L;
        Integer in = null;
        while (true) {
            // Only what this look finds counts: the page of an earlier one may be gone.
            Focus found = new Focus();
            // Only the window that has focus now: a dialog on top must not send the text to a field
            // still focused in the window below it. Right after connecting the list may still be empty.
            AccessibilityWindowInfo window = focusedWindow(ua, displayId);
            if (window != null) {
                if (in == null) in = window.getId();
                // Also one that does not show its controls yet.
                found.moved = in != window.getId();
                if (found.moved) return found;
            } else {
                found.moved = in != null;
            }
            AccessibilityNodeInfo root = window == null ? null : window.getRoot();
            if (root != null) {
                if (seen == 0L) seen = SystemClock.uptimeMillis();
                found.until = seen + (wait ? WALK_MS : WEB_FIELD_MS);
                AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (focused != null && focused.isEditable()) {
                    found.field = focused;
                    return found;
                }
                found.field = focusedField(focused != null ? focused : root, 0, found);
                if (found.field != null) return found;
                // A page that does not have the focus gets no keys either.
                if (focused == null) found.page = false;
            }
            long now = SystemClock.uptimeMillis();
            if (!wait || (seen == 0L ? now - start > 1_500L : now - seen >= (found.page ? WEB_FIELD_MS : FIELD_MS))) return found;
            SystemClock.sleep(80L);
            // What was read a moment ago would be handed out again.
            if (Build.VERSION.SDK_INT >= 34) ua.clearCache();
        }
    }

    /** The text field with the focus in [node]; tells [found] when it comes by a web page (engines name it, or their package, "webview"). */
    private static AccessibilityNodeInfo focusedField(AccessibilityNodeInfo node, int depth, Focus found) {
        if (node.isFocused() && node.isEditable() && node.isEnabled() && node.isVisibleToUser()) return node;
        CharSequence name = node.getClassName();
        if (name != null && name.toString().toLowerCase(java.util.Locale.ROOT).contains("webview")) found.page = true;
        if (depth >= MAX_DEPTH) return null;
        int children = node.getChildCount();
        for (int i = 0; i < children; i++) {
            // Each child may be a call to the app, also one that turns out not to be there.
            if (found.left-- <= 0 || SystemClock.uptimeMillis() >= found.until) return null;
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo field = child == null ? null : focusedField(child, depth + 1, found);
            if (field != null) return field;
        }
        return null;
    }

    private static boolean setText(AccessibilityNodeInfo field, String text) {
        android.os.Bundle arguments = new android.os.Bundle();
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) return true;
        // Web engines also say no when only putting the cursor behind the text failed.
        return !field.isPassword() && !text.isEmpty() && field.refresh()
                && field.getText() != null && text.contentEquals(field.getText());
    }

    /**
     * Puts [text] into the focused text field on [displayId], replacing what it holds, without the
     * clipboard. 1 set, 0 no text field focused, -1 the field refused it, -2 not possible here, -3 (on
     * a virtual display) a web page has the focus, but shows no field with it.
     */
    static int setFocusedText(int displayId, String text) {
        if (Build.VERSION.SDK_INT < 30) return -2;
        UiAutomation held = null;
        try {
            Focus focus = focus(held = acquire(), displayId, true);
            if (focus.field == null) return focus.page && displayId != 0 ? -3 : 0;
            return setText(focus.field, text) ? 1 : -1;
        } catch (Throwable t) {
            Main.logToFile("UiTree.setFocusedText failed on display " + displayId + ": " + t, t);
            invalidate(held);
            held = finish(held, false);
            return -2;
        } finally {
            // On the main display the shell's own `uiautomator dump` needs the system's single UI
            // connection right after typing, so it is let go at once when nothing else uses it.
            finish(held, displayId == 0);
        }
    }

    /**
     * Puts [text] into the text field with the cursor on [displayId] if it is empty: 1 done. 0 nothing
     * was changed, -1 the same, as the field is for a password (what it holds cannot be told), -2 the
     * same, as another window came up meanwhile.
     */
    static int fillEmptyField(int displayId, String text) {
        if (Build.VERSION.SDK_INT < 30) return 0;
        UiAutomation held = null;
        try {
            Focus focus = focus(held = acquire(), displayId, true);
            if (focus.moved) return -2;
            AccessibilityNodeInfo field = focus.field;
            if (field == null) return 0;
            if (field.isPassword()) return -1;
            CharSequence now = field.getText();
            boolean empty = now == null || now.length() == 0 || field.isShowingHintText();
            return empty && setText(field, text) ? 1 : 0;
        } catch (Throwable t) {
            Main.logToFile("UiTree.fillEmptyField failed on display " + displayId + ": " + t, t);
            invalidate(held);
            return 0;
        } finally {
            if (held != null) done(held);
        }
    }

    /**
     * Whether the text field with the cursor on [displayId] is the one at [x], [y] (below 0: wherever
     * it is), as it is right now: 0 no, 1 yes, 2 yes and it is for a password.
     */
    static int fieldAt(int displayId, int x, int y) {
        if (Build.VERSION.SDK_INT < 30) return 0;
        UiAutomation held = null;
        try {
            held = acquire();
            if (Build.VERSION.SDK_INT >= 34) held.clearCache();
            AccessibilityNodeInfo field = focus(held, displayId, false).field;
            if (field == null) return 0;
            Rect bounds = new Rect();
            field.getBoundsInScreen(bounds);
            return x >= 0 && y >= 0 && !bounds.contains(x, y) ? 0 : field.isPassword() ? 2 : 1;
        } catch (Throwable t) {
            Main.logToFile("UiTree.fieldAt failed on display " + displayId + ": " + t, t);
            invalidate(held);
            return 0;
        } finally {
            if (held != null) done(held);
        }
    }

    /** [done] with [ua] (if any), then closes it right away when asked and nobody else uses it. Always null. */
    private static UiAutomation finish(UiAutomation ua, boolean release) {
        if (ua == null) return null;
        done(ua);
        if (release) {
            synchronized (lock) {
                if (ua == automation && !users.containsKey(ua)) invalidate(ua);
            }
        }
        return null;
    }

    /** The display's window with input focus, else its active one; null when there is neither. */
    private static AccessibilityWindowInfo focusedWindow(UiAutomation ua, int displayId) {
        SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
        List<AccessibilityWindowInfo> windows = all == null ? null : all.get(displayId);
        if (windows == null || windows.isEmpty()) return null;
        for (AccessibilityWindowInfo window : windows) {
            if (window.isFocused()) return window;
        }
        for (AccessibilityWindowInfo window : windows) {
            if (window.isActive()) return window;
        }
        return null;
    }

    /** A call that got [ua] from [acquire] is done with it; a connection no longer handed out closes with its last user. */
    private static void done(UiAutomation ua) {
        synchronized (lock) {
            Integer n = users.get(ua);
            int left = n == null ? 0 : Math.max(0, n - 1);
            if (left == 0) users.remove(ua); else users.put(ua, left);
            lastUse = SystemClock.uptimeMillis();
            if (left == 0 && ua != automation) close(ua);
        }
    }

    /** [ua] failed (or idles): new calls get a fresh connection; [ua] closes once its last user is done. */
    private static void invalidate(UiAutomation ua) {
        synchronized (lock) {
            if (ua == null) return;
            if (ua == automation) {
                automation = null;
                synchronized (lastEvent) {
                    lastEvent.clear();
                }
            }
            if (!users.containsKey(ua)) close(ua);
        }
    }

    private static void close(UiAutomation ua) {
        if (!threads.containsKey(ua)) return;
        try {
            disconnect(ua);
        } catch (Throwable t) {
            stale.add(ua);
            Main.logToFile("UiTree disconnect failed: " + t, null);
        }
        HandlerThread thread = threads.remove(ua);
        if (thread != null) thread.quitSafely();
        Main.logToFile("UiTree released after " + (SystemClock.uptimeMillis() - connectedAt) + "ms", null);
    }

    private static void disconnect(UiAutomation ua) throws Exception {
        Method disconnect = UiAutomation.class.getDeclaredMethod("disconnect");
        disconnect.setAccessible(true);
        // Checked against the uid that connected: always this process's own (see connect).
        long identity = Binder.clearCallingIdentity();
        try {
            disconnect.invoke(ua);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            // Already gone is what we wanted.
            if (cause instanceof IllegalStateException) return;
            throw cause instanceof Exception ? (Exception) cause : e;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static void disconnectStale() {
        for (int i = stale.size() - 1; i >= 0; i--) {
            try {
                disconnect(stale.get(i));
                stale.remove(i);
            } catch (Throwable t) {
                Main.logToFile("UiTree stale disconnect failed: " + t, null);
            }
        }
    }

    /** The connection, counted as in use until [done]. */
    private static UiAutomation acquire() throws Exception {
        synchronized (lock) {
            lastUse = SystemClock.uptimeMillis();
            if (automation == null) automation = connect();
            Integer n = users.get(automation);
            users.put(automation, n == null ? 1 : n + 1);
            return automation;
        }
    }

    private static UiAutomation connect() throws Exception {
        disconnectStale();
        HandlerThread handlerThread = new HandlerThread("ShowerUiTree");
        handlerThread.start();
        UiAutomation ua = null;
        boolean connected = false;
        // Usually reached inside a call from the app: connecting with the app's uid as the owner
        // would make the later disconnect (from the idle releaser) fail as "not trusted", leaving
        // the system's single UI connection taken until this process dies.
        long identity = Binder.clearCallingIdentity();
        try {
            Class<?> connectionClass = Class.forName("android.app.UiAutomationConnection");
            Class<?> connectionInterface = Class.forName("android.app.IUiAutomationConnection");
            Constructor<?> connectionConstructor = connectionClass.getDeclaredConstructor();
            connectionConstructor.setAccessible(true);
            Object connection = connectionConstructor.newInstance();
            Constructor<UiAutomation> constructor =
                    UiAutomation.class.getDeclaredConstructor(Looper.class, connectionInterface);
            constructor.setAccessible(true);
            ua = constructor.newInstance(handlerThread.getLooper(), connection);
            Method connect = UiAutomation.class.getDeclaredMethod("connect", int.class);
            connect.setAccessible(true);
            // Operit's own accessibility service must keep running.
            connect.invoke(ua, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            connected = true;
            AccessibilityServiceInfo info = ua.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
            ua.setServiceInfo(info);
            try {
                eventDisplayId = AccessibilityEvent.class.getMethod("getDisplayId");
            } catch (NoSuchMethodException e) {
                eventDisplayId = null;
            }
            ua.setOnAccessibilityEventListener(new UiAutomation.OnAccessibilityEventListener() {
                @Override
                public void onAccessibilityEvent(AccessibilityEvent event) {
                    Method method = eventDisplayId;
                    if (method == null) return;
                    try {
                        int display = (Integer) method.invoke(event);
                        synchronized (lastEvent) {
                            lastEvent.put(display, SystemClock.uptimeMillis());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            // Set up halfway: it must not stay registered, or no UI connection works until a restart.
            if (ua != null && connected) {
                try {
                    disconnect(ua);
                } catch (Throwable d) {
                    stale.add(ua);
                    Main.logToFile("UiTree disconnect after failed setup failed: " + d, null);
                }
            }
            handlerThread.quitSafely();
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() instanceof Exception) {
                throw (Exception) t.getCause();
            }
            throw t instanceof Exception ? (Exception) t : new RuntimeException(t);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        threads.put(ua, handlerThread);
        connectedAt = SystemClock.uptimeMillis();
        Main.logToFile("UiTree connected", null);
        startReleaser();
        return ua;
    }

    private static void startReleaser() {
        if (releaser != null && releaser.isAlive()) return;
        releaser = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    SystemClock.sleep(1_000L);
                    synchronized (lock) {
                        // Cleared under the lock, so a connection made after this check starts a releaser of its own.
                        if (automation == null) {
                            releaser = null;
                            return;
                        }
                        if (!users.containsKey(automation) && SystemClock.uptimeMillis() - lastUse >= IDLE_RELEASE_MS) {
                            invalidate(automation);
                            releaser = null;
                            return;
                        }
                    }
                }
            }
        }, "ShowerUiTreeRelease");
        releaser.setDaemon(true);
        releaser.start();
    }

    private static AccessibilityNodeInfo root(UiAutomation ua, int displayId) {
        SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
        List<AccessibilityWindowInfo> windows = all == null ? null : all.get(displayId);
        if (windows == null || windows.isEmpty()) return null;
        AccessibilityWindowInfo chosen = null;
        for (AccessibilityWindowInfo window : windows) {
            if (window.isActive()) {
                chosen = window;
                break;
            }
        }
        if (chosen == null) {
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    chosen = window;
                    break;
                }
            }
        }
        if (chosen == null) chosen = windows.get(0);
        return chosen.getRoot();
    }

    private static void node(StringBuilder out, AccessibilityNodeInfo node, int index, int depth, int[] count) {
        if (count[0]++ >= MAX_NODES) return;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        out.append("<node index=\"").append(index).append('"');
        attr(out, "text", node.getText());
        attr(out, "resource-id", node.getViewIdResourceName());
        attr(out, "class", node.getClassName());
        attr(out, "package", node.getPackageName());
        attr(out, "content-desc", node.getContentDescription());
        flag(out, "checkable", node.isCheckable());
        flag(out, "checked", node.isChecked());
        flag(out, "clickable", node.isClickable());
        flag(out, "enabled", node.isEnabled());
        flag(out, "focusable", node.isFocusable());
        flag(out, "focused", node.isFocused());
        flag(out, "scrollable", node.isScrollable());
        flag(out, "long-clickable", node.isLongClickable());
        flag(out, "password", node.isPassword());
        flag(out, "selected", node.isSelected());
        out.append(" bounds=\"[").append(bounds.left).append(',').append(bounds.top).append("][")
                .append(bounds.right).append(',').append(bounds.bottom).append("]\">");
        if (depth < MAX_DEPTH) {
            int childIndex = 0;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) continue;
                if (child.isVisibleToUser()) node(out, child, childIndex++, depth + 1, count);
            }
        }
        out.append("</node>");
    }

    private static void flag(StringBuilder out, String name, boolean value) {
        out.append(' ').append(name).append("=\"").append(value).append('"');
    }

    private static void attr(StringBuilder out, String name, CharSequence value) {
        out.append(' ').append(name).append("=\"");
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '&': out.append("&amp;"); break;
                    case '<': out.append("&lt;"); break;
                    case '>': out.append("&gt;"); break;
                    case '"': out.append("&quot;"); break;
                    case '\n': out.append("&#10;"); break;
                    case '\r': out.append("&#13;"); break;
                    case '\t': out.append("&#9;"); break;
                    default:
                        // XML 1.0 cannot carry other control characters or lone surrogates.
                        if (c < 0x20 || (c >= 0xFFFE)) break;
                        if (Character.isHighSurrogate(c)) {
                            if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                                out.append(c).append(value.charAt(++i));
                            }
                            break;
                        }
                        if (Character.isLowSurrogate(c)) break;
                        out.append(c);
                }
            }
        }
        out.append('"');
    }
}
