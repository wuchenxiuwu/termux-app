package com.termux.view;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import com.termux.terminal.TerminalSession;

/**
 * The interface for communication between {@link TerminalView} and its client.
 *
 * Contract notes:
 *  - Callbacks are typically invoked on the UI thread. Implementations should avoid long/blocking
 *    work on these callbacks and offload heavy work to background threads.
 *  - {@link MotionEvent} and {@link KeyEvent} instances may be recycled by the framework. Do not
 *    retain references to them; if you need to keep them beyond the callback, make a copy
 *    (e.g. {@link MotionEvent#obtain(MotionEvent)}).
 *  - Nullability is documented on each method. Implementations SHOULD handle null defensively
 *    where {@code @Nullable} is used.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     * Implementations should validate the value; a non-finite or non-positive scale should be
     * ignored or clamped by the implementation.
     *
     * @param scale scale factor (should be finite and > 0)
     * @return effective scale applied. Default implementation validates and returns a clamped
     *     value of at least 0.01f.
     */
    default float onScale(float scale) {
        if (!Float.isFinite(scale)) return 1.0f;
        if (scale <= 0f) return 1.0f;
        return scale;
    }

    /**
     * On a single tap on the terminal if terminal mouse reporting not enabled.
     * @param e MotionEvent for the tap; never null when delivered from the view, but may be null in
     *          tests or synthetic calls.
     */
    default void onSingleTapUp(@NonNull MotionEvent e) { }

    /** Should the device back button be mapped to ESC? */
    default boolean shouldBackButtonBeMappedToEscape() { return false; }

    /** Whether to enforce char-based input. */
    default boolean shouldEnforceCharBasedInput() { return false; }

    /** Workaround for Ctrl+Space handling on some IMEs. */
    default boolean shouldUseCtrlSpaceWorkaround() { return false; }

    /** Whether the TerminalView is currently selected. */
    default boolean isTerminalViewSelected() { return true; }

    /** Notifies changes to copy-mode state. */
    default void copyModeChanged(boolean copyMode) { }

    /**
     * Key down event. Return true if handled.
     * @param keyCode key code from Android.
     * @param e the KeyEvent; may be null in synthetic calls.
     * @param session associated terminal session; may be null.
     */
    default boolean onKeyDown(int keyCode, @Nullable KeyEvent e, @Nullable TerminalSession session) {
        return false;
    }

    /**
     * Key up event. Return true if handled.
     * Note: older implementations may not expect a session; a nullable session is provided for
     * convenience. Implementations that don't need session can ignore it.
     */
    default boolean onKeyUp(int keyCode, @Nullable KeyEvent e) {
        return false;
    }

    /** Long press on the terminal. Return true if handled. */
    default boolean onLongPress(@NonNull MotionEvent event) { return false; }

    default boolean readControlKey() { return false; }

    default boolean readAltKey() { return false; }

    default boolean readShiftKey() { return false; }

    default boolean readFnKey() { return false; }

    /**
     * Invoked when a Unicode code point is produced by the IME or input pipeline.
     * Implementations should validate code points with {@link Character#isValidCodePoint(int)} if
     * they intend to convert them to char/strings.
     *
     * @param codePoint Unicode code point
     * @param ctrlDown whether control is down
     * @param session associated terminal session; may be null
     * @return true if handled
     */
    default boolean onCodePoint(int codePoint, boolean ctrlDown, @Nullable TerminalSession session) {
        if (!Character.isValidCodePoint(codePoint)) return false;
        return false;
    }

    /** Called when emulator is set on the TerminalView. */
    default void onEmulatorSet() { }

    /* Logging helpers - default no-op implementations so implementers only override what they need. */
    default void logError(@NonNull String tag, @NonNull String message) { }
    default void logWarn(@NonNull String tag, @NonNull String message) { }
    default void logInfo(@NonNull String tag, @NonNull String message) { }
    default void logDebug(@NonNull String tag, @NonNull String message) { }
    default void logVerbose(@NonNull String tag, @NonNull String message) { }

    /**
     * Legacy method accepting Exception. Default is a no-op. New code may prefer the Throwable
     * overload below.
     */
    default void logStackTraceWithMessage(@NonNull String tag, @NonNull String message, @Nullable Exception e) { }

    /** Legacy method accepting Exception. */
    default void logStackTrace(@NonNull String tag, @Nullable Exception e) { }

    /**
     * Overloads accepting Throwable to allow callers to pass Errors as well as Exceptions.
     * By default they delegate to the Exception-based methods when appropriate.
     */
    default void logStackTraceWithMessage(@NonNull String tag, @NonNull String message, @Nullable Throwable t) {
        if (t instanceof Exception) logStackTraceWithMessage(tag, message, (Exception) t);
        // otherwise: default no-op; implementations can override this overload directly
    }

    default void logStackTrace(@NonNull String tag, @Nullable Throwable t) {
        if (t instanceof Exception) logStackTrace(tag, (Exception) t);
    }
}
