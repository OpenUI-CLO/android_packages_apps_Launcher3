/*
 * Copyright (C) 2026 The OpenUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.quickstep.inputconsumers;

import static android.view.MotionEvent.ACTION_DOWN;

import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;

import android.graphics.Insets;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.WindowInsets;

import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.quickstep.InputConsumer;

import java.util.ArrayList;
import java.util.function.BooleanSupplier;

/**
 * Gives home the touches made while the window of an app is still closing over it. The system
 * keeps sending them to that window, or to nobody, until its transition advances.
 */
@UiThread
public class HomeReturnInputConsumer implements InputConsumer {

    /** Time that the window of the app can still get the touches. */
    private static final long RETURN_DURATION_MS = 350;
    /** Time for home to get the touch by itself. */
    private static final long OWN_TOUCH_DELAY_MS = 16;
    /** Time for launcher to know that the app is closing, if the touch came first. */
    private static final long MAX_DECISION_DELAY_MS = 80;

    private static long sReturnTime = -RETURN_DURATION_MS;
    private static long sLastHomeDownTime = -1;

    private final QuickstepLauncher mLauncher;
    private final int mDisplayId;
    private final BooleanSupplier mIsHomeCovered;
    private final InputConsumer mHomeConsumer;
    private final ArrayList<MotionEvent> mPendingEvents = new ArrayList<>();
    private boolean mIsDecided;
    private boolean mIsForHome;

    /**
     * @param isHomeCovered whether a window of the system, such as the notification shade, is over
     *                      home and gets its touches
     * @param homeConsumer sends the events to home and takes them from the other windows
     */
    public HomeReturnInputConsumer(QuickstepLauncher launcher, int displayId,
            BooleanSupplier isHomeCovered, InputConsumer homeConsumer) {
        mLauncher = launcher;
        mDisplayId = displayId;
        mIsHomeCovered = isHomeCovered;
        mHomeConsumer = homeConsumer;
    }

    /** Called when the window of an app starts closing to home. */
    public static void onReturnToHome() {
        sReturnTime = SystemClock.uptimeMillis();
    }

    /** Called when home launches an app: its window gets the next touches. */
    public static void onAppLaunch() {
        sReturnTime = -RETURN_DURATION_MS;
    }

    /** Called when home gets a touch in the usual way. */
    public static void onHomeTouch(MotionEvent ev) {
        if (ev.getActionMasked() == ACTION_DOWN) {
            sLastHomeDownTime = ev.getDownTime();
        }
    }

    private static boolean isReturning() {
        return SystemClock.uptimeMillis() - sReturnTime < RETURN_DURATION_MS;
    }

    /**
     * Whether a touch may be lost if this consumer does not look after it.
     *
     * @param isHomeOnTop whether home is already the top task, even if its window is not
     */
    public static boolean isNeeded(@Nullable QuickstepLauncher launcher, MotionEvent ev,
            boolean isHomeOnTop) {
        if (launcher == null || launcher.hasWindowFocus() && !isReturning()
                || !launcher.isStarted() && !isHomeOnTop) {
            return false;
        }
        WindowInsets insets = launcher.getRootView().getRootWindowInsets();
        if (insets == null) {
            return false;
        }
        // Leave the back gesture and the status bar alone.
        Insets edges = insets.getInsets(WindowInsets.Type.systemGestures());
        return ev.getRawX() >= edges.left
                && ev.getRawX() < launcher.getRootView().getWidth() - edges.right
                && ev.getRawY() >= insets.getInsets(WindowInsets.Type.statusBars()).top;
    }

    @Override
    public int getType() {
        return TYPE_NO_OP;
    }

    @Override
    public int getDisplayId() {
        return mDisplayId;
    }

    @Override
    public void onMotionEvent(MotionEvent ev) {
        if (mIsDecided) {
            if (mIsForHome) {
                mHomeConsumer.onMotionEvent(ev);
            }
            return;
        }
        if (mPendingEvents.isEmpty()) {
            long downTime = ev.getDownTime();
            MAIN_EXECUTOR.getHandler().postDelayed(() -> decide(downTime), OWN_TOUCH_DELAY_MS);
        }
        mPendingEvents.add(MotionEvent.obtain(ev));
    }

    private void decide(long downTime) {
        boolean isLost = sLastHomeDownTime != downTime;
        if (isLost && !isReturning()
                && SystemClock.uptimeMillis() - downTime < MAX_DECISION_DELAY_MS) {
            MAIN_EXECUTOR.getHandler().postDelayed(() -> decide(downTime), OWN_TOUCH_DELAY_MS);
            return;
        }
        mIsDecided = true;
        mIsForHome = isLost && isReturning() && mLauncher.isStarted()
                && !mIsHomeCovered.getAsBoolean();
        for (MotionEvent ev : mPendingEvents) {
            if (mIsForHome) {
                mHomeConsumer.onMotionEvent(ev);
            }
            ev.recycle();
        }
        mPendingEvents.clear();
    }
}
