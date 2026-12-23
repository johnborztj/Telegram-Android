package org.telegram.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Fast Terminal — a lightweight local shell inside Telegram.
 *
 * Opened by holding the compose (pencil) button in the chats list.
 * Runs /system/bin/sh as the app's own sandboxed uid (u0_a…, the
 * "primary user" Telegram uid on this device). No root, no pty —
 * plain pipes with a merged stdout/stderr stream, good enough for
 * exploring the filesystem and running system binaries.
 *
 * The shell process intentionally survives fragment navigation
 * (static fields) so you can close the tab and come back.
 */
public class TerminalFragment extends BaseFragment {

    private static Process shellProcess;
    private static OutputStream shellStdin;
    private static final StringBuilder OUT = new StringBuilder();

    private static final int BG = 0xFF0B0F14;
    private static final int PANEL = 0xFF141A21;
    private static final int FG = 0xFFD7E3EE;
    private static final int ACCENT = 0xFF8BC34A;
    private static final int MAX_BUFFER = 200_000;

    private ScrollView scrollView;
    private TextView outputView;
    private EditText inputView;
    private volatile boolean viewReady;

    @Override
    public View createView(Context context) {
        actionBar.setTitle("Fast Terminal");
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(10));

        scrollView = new ScrollView(context);
        scrollView.setFillViewport(true);
        outputView = new TextView(context);
        outputView.setTypeface(Typeface.MONOSPACE);
        outputView.setTextSize(12);
        outputView.setTextColor(FG);
        outputView.setTextIsSelectable(true);
        scrollView.addView(outputView, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        LinearLayout tools = new LinearLayout(context);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.END);
        tools.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        tools.addView(makeTool(context, "^C", () -> sendRaw("\u0003")));
        tools.addView(makeTool(context, "clear", () -> {
            synchronized (OUT) { OUT.setLength(0); }
            refreshOutput();
        }));
        tools.addView(makeTool(context, "kill", this::killShell));
        root.addView(tools, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(34)));

        inputView = new EditText(context);
        inputView.setTypeface(Typeface.MONOSPACE);
        inputView.setTextSize(13);
        inputView.setTextColor(FG);
        inputView.setHintTextColor(0xFF556677);
        inputView.setHint("$ command");
        inputView.setSingleLine(true);
        inputView.setBackgroundColor(PANEL);
        inputView.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8));
        inputView.setImeOptions(EditorInfo.IME_ACTION_SEND);
        inputView.setInputType(EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputView.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCommand();
                return true;
            }
            return false;
        });
        root.addView(inputView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(42)));

        fragmentView = root;
        viewReady = true;
        ensureShell();
        refreshOutput();
        inputView.requestFocus();
        inputView.post(() -> AndroidUtilities.showKeyboard(inputView));
        return root;
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        viewReady = false;
        // Deliberately keep the shell running between visits.
    }

    private TextView makeTool(Context context, String label, Runnable action) {
        TextView b = new TextView(context);
        b.setText(label);
        b.setTypeface(Typeface.MONOSPACE);
        b.setTextSize(12);
        b.setTextColor(ACCENT);
        b.setGravity(Gravity.CENTER);
        b.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.rightMargin = AndroidUtilities.dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private void ensureShell() {
        if (shellProcess != null && shellProcess.isAlive()) {
            return;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-i");
            pb.redirectErrorStream(true);
            java.util.Map<String, String> env = pb.environment();
            env.put("PATH", "/system/bin:/system/xbin:/vendor/bin:/odm/bin:/apex/com.android.runtime/bin");
            env.put("HOME", ApplicationLoader.applicationContext.getFilesDir().getAbsolutePath());
            env.put("TMPDIR", ApplicationLoader.applicationContext.getCacheDir().getAbsolutePath());
            env.put("TERM", "dumb");
            env.put("PS1", "tg$ ");
            shellProcess = pb.start();
            shellStdin = shellProcess.getOutputStream();
            synchronized (OUT) {
                OUT.append("=== Fast Terminal ===\n")
                   .append("uid ").append(android.os.Process.myUid())
                   .append(" — running as Telegram's sandboxed user\n")
                   .append("system binaries only; try: id, ls /sdcard, uptime\n\n");
            }
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(shellProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[1024];
                    int n;
                    while ((n = br.read(buf)) > 0) {
                        synchronized (OUT) {
                            OUT.append(buf, 0, n);
                            if (OUT.length() > MAX_BUFFER) OUT.delete(0, OUT.length() - 150_000);
                        }
                        if (viewReady) AndroidUtilities.runOnUIThread(this::refreshOutput);
                    }
                } catch (Exception ignored) { }
                shellStdin = null;
                synchronized (OUT) { OUT.append("\n[shell exited]\n"); }
                if (viewReady) AndroidUtilities.runOnUIThread(this::refreshOutput);
            }, "FastTerminalReader");
            reader.setDaemon(true);
            reader.start();
            sendRaw("id\n");
        } catch (Exception e) {
            synchronized (OUT) { OUT.append("failed to start shell: ").append(e).append("\n"); }
            refreshOutput();
        }
    }

    private void sendCommand() {
        Editable text = inputView.getText();
        String cmd = text == null ? "" : text.toString();
        inputView.setText("");
        ensureShell();
        sendRaw(cmd + "\n");
    }

    private void sendRaw(String s) {
        try {
            if (shellStdin != null) {
                shellStdin.write(s.getBytes(StandardCharsets.UTF_8));
                shellStdin.flush();
            } else {
                append("no shell — tap any key again\n");
            }
        } catch (Exception e) {
            append("write failed: " + e + "\n");
        }
    }

    private void killShell() {
        if (shellProcess != null) {
            shellProcess.destroy();
        }
    }

    private void append(String s) {
        synchronized (OUT) { OUT.append(s); }
        refreshOutput();
    }

    private void refreshOutput() {
        if (!viewReady || outputView == null) {
            return;
        }
        String text;
        synchronized (OUT) { text = OUT.toString(); }
        outputView.setText(text);
        scrollView.post(() -> scrollView.fullScroll(View.FOCUS_DOWN));
    }
}
