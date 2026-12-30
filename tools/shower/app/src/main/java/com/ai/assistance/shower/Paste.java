package com.ai.assistance.shower;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.view.KeyEvent;

import com.ai.assistance.shower.shell.FakeContext;

/**
 * Puts in text no keyboard has keys for (such as Chinese) at the cursor of a display by pasting it, and
 * gives the clipboard back what the user had copied. Only for text the user typed or pasted themselves.
 */
final class Paste {
    /** The key is done before a web page has read the clipboard. */
    private static final long READ_MS = 800L;

    private Paste() {
    }

    /** False when it was not pasted; what the user had copied is still there then too. */
    static synchronized boolean paste(InputController input, String text) {
        ClipboardManager clipboard = (ClipboardManager) FakeContext.get().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return false;
        ClipData copied = clipboard.getPrimaryClip();
        if (holds(copied, text)) return press(input);
        // A copied picture or file could not be put back from here, so it is not pushed out.
        if (copied == null ? clipboard.hasPrimaryClip() : !isText(copied)) return false;
        ClipData ours = ClipData.newPlainText("orbit-" + SystemClock.uptimeMillis(), text);
        mark(ours, true);
        clipboard.setPrimaryClip(ours);
        try {
            if (!holds(clipboard.getPrimaryClip(), text)) return false;
            boolean pasted = press(input);
            SystemClock.sleep(READ_MS);
            return pasted;
        } finally {
            ClipData now = clipboard.getPrimaryClip();
            // Anything copied meanwhile stays.
            if (now != null && String.valueOf(ours.getDescription().getLabel()).contentEquals(String.valueOf(now.getDescription().getLabel()))) {
                if (copied != null) {
                    mark(copied, false);
                    clipboard.setPrimaryClip(copied);
                } else if (Build.VERSION.SDK_INT >= 28) {
                    clipboard.clearPrimaryClip();
                }
            }
        }
    }

    private static boolean press(InputController input) {
        try {
            input.injectKey(KeyEvent.KEYCODE_PASTE);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    private static boolean holds(ClipData clip, String text) {
        return clip != null && clip.getItemCount() == 1 && clip.getItemAt(0).getText() != null
                && text.contentEquals(clip.getItemAt(0).getText());
    }

    private static boolean isText(ClipData clip) {
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            if (item.getUri() != null || item.getIntent() != null) return false;
        }
        return true;
    }

    /** Neither putting it there nor putting it back shows the phone's "copied" preview; [secret]: keyboards should not keep it. */
    private static void mark(ClipData clip, boolean secret) {
        ClipDescription description = clip.getDescription();
        PersistableBundle extras = description.getExtras() == null ? new PersistableBundle() : new PersistableBundle(description.getExtras());
        if (secret) extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        extras.putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true);
        description.setExtras(extras);
    }
}
