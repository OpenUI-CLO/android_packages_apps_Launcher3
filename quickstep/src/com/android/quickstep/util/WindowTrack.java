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
package com.android.quickstep.util;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_HOME;
import static android.view.WindowManager.TRANSIT_OPEN;
import static android.view.WindowManager.TRANSIT_TO_FRONT;

import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;

import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.RemoteAnimationTarget;
import android.view.SurfaceControl;
import android.window.TransitionInfo;

import androidx.annotation.BinderThread;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import java.util.ArrayList;

/**
 * Follows the window of a task while launcher animates it, so that the animation that interrupts
 * this one can start from where the window is instead of from where it was going.
 */
@UiThread
public final class WindowTrack {

    private static final long MAX_AGE_MS = 300;
    /** Time for the next transition to start before a held window goes back to normal. */
    private static final long MAX_HOLD_MS = 500;

    private static final ArrayList<WindowTrack> sTracks = new ArrayList<>();

    /** Window of the last animation that was interrupted, for the binder thread. */
    @Nullable
    private static volatile Snapshot sInterrupted;

    /** Window of the last frame of any animation, for the binder thread. */
    @Nullable
    private static volatile Snapshot sLast;

    /** Surface of the task that stays where its animation was interrupted. */
    @Nullable
    private static SurfaceControl sHeldTask;

    private final int mTaskId;
    @Nullable
    private final Runnable mOnTakenOver;

    private final Matrix mMatrix = new Matrix();
    private final Rect mCrop = new Rect();
    private float mCornerRadius;
    private float mAlpha = 1;
    private long mUpdateTime;
    private boolean mTakenOver;
    private boolean mFinished;
    private boolean mInterrupted;
    /** Where the window was left when the system ended the transition of this animation. */
    @Nullable
    private volatile Snapshot mHeld;

    /**
     * @param onTakenOver ends the animation when another one takes the window over. If null, the
     *                    animation runs until its end and the new one follows it meanwhile.
     */
    public WindowTrack(int taskId, @Nullable Runnable onTakenOver) {
        mTaskId = taskId;
        mOnTakenOver = onTakenOver;
    }

    /** Records the window of the current frame, with the matrix and crop of its leash. */
    public void update(Matrix matrix, Rect crop, float cornerRadius, float alpha) {
        if (mFinished || mTaskId == -1 || (mTakenOver && mOnTakenOver != null)
                || mHeld != null) {
            return;
        }
        if (mUpdateTime == 0) {
            sTracks.removeIf(track -> track.mInterrupted && !isRecent(track.mUpdateTime));
            sTracks.add(this);
        }
        mMatrix.set(matrix);
        mCrop.set(crop);
        mCornerRadius = cornerRadius;
        mAlpha = alpha;
        mUpdateTime = SystemClock.uptimeMillis();
        sLast = createSnapshot();
    }

    private Snapshot createSnapshot() {
        float[] matrix = new float[9];
        mMatrix.getValues(matrix);
        return new Snapshot(this, matrix, new Rect(mCrop), mCornerRadius, mUpdateTime);
    }

    /** Called when the animation of the window is canceled: the window stays where it is. */
    public void interrupt() {
        if (mUpdateTime == 0 || mFinished) {
            return;
        }
        mInterrupted = true;
        // Its icon is gone: only the window is left.
        mAlpha = 1;
        if (mHeld == null) {
            sInterrupted = createSnapshot();
        }
    }

    /** Whether an animation has just been interrupted, so another one is about to start. */
    public static boolean hasInterruptedWindow() {
        Snapshot snapshot = sInterrupted;
        return snapshot != null && isRecent(snapshot.time);
    }

    /** Whether the window of an app is moving, or has just stopped. */
    public static boolean isWindowMoving() {
        for (int i = sTracks.size() - 1; i >= 0; i--) {
            if (isRecent(sTracks.get(i).mUpdateTime)) {
                return true;
            }
        }
        return false;
    }

    /** Tasks of a transition that opens an app from home, to be able to hold its window. */
    @Nullable
    public static OpeningTask findOpeningTask(TransitionInfo info) {
        TransitionInfo.Change app = null;
        TransitionInfo.Change home = null;
        TransitionInfo.Change wallpaper = null;
        for (TransitionInfo.Change change : info.getChanges()) {
            if (change.getTaskInfo() == null) {
                if (change.hasFlags(TransitionInfo.FLAG_IS_WALLPAPER)) {
                    wallpaper = change;
                }
                continue;
            }
            if (change.getTaskInfo().getActivityType() == ACTIVITY_TYPE_HOME) {
                home = change;
            } else if (isOpeningMode(change.getMode())) {
                if (app != null) {
                    return null;
                }
                app = change;
            }
        }
        if (app == null || home == null || isOpeningMode(home.getMode())) {
            return null;
        }
        return new OpeningTask(app.getTaskInfo().taskId,
                new SurfaceControl(app.getLeash(), "WindowTrack"),
                new SurfaceControl(home.getLeash(), "WindowTrack"),
                wallpaper == null
                        ? null : new SurfaceControl(wallpaper.getLeash(), "WindowTrack"));
    }

    private static boolean isOpeningMode(int mode) {
        return mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT;
    }

    /**
     * Leaves the window of an interrupted animation in its place, over home, when its transition
     * finishes. Otherwise it is seen in full screen until the transition of the gesture starts.
     *
     * @param isGestureStarting whether the transition finishes because of a gesture, even if the
     *                          UI thread does not know it yet
     */
    @BinderThread
    public static void holdInterruptedWindow(OpeningTask task, boolean isGestureStarting,
            SurfaceControl.Transaction finishTransaction) {
        Snapshot snapshot = sInterrupted;
        if (snapshot == null && isGestureStarting) {
            snapshot = sLast;
        }
        if (snapshot == null || !isRecent(snapshot.time)
                || snapshot.track.mTaskId != task.taskId || !task.app.isValid()) {
            return;
        }
        snapshot.track.mHeld = snapshot;
        sInterrupted = snapshot;
        SurfaceControl held = new SurfaceControl(task.app, "WindowTrack");
        synchronized (WindowTrack.class) {
            sHeldTask = held;
        }
        snapshot.applyTo(finishTransaction, held);
        if (task.home.isValid()) {
            finishTransaction.show(task.home);
        }
        if (task.wallpaper != null && task.wallpaper.isValid()) {
            finishTransaction.show(task.wallpaper);
        }
        MAIN_EXECUTOR.getHandler().postDelayed(() -> {
            synchronized (WindowTrack.class) {
                if (sHeldTask != held) {
                    return;
                }
            }
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                releaseHeldTask(t);
                t.apply();
            }
        }, MAX_HOLD_MS);
    }

    private static void releaseHeldTask(SurfaceControl.Transaction t) {
        final SurfaceControl held;
        synchronized (WindowTrack.class) {
            held = sHeldTask;
            sHeldTask = null;
        }
        if (held != null && held.isValid()) {
            t.setMatrix(held, 1, 0, 0, 1);
            t.setPosition(held, 0, 0);
            t.setWindowCrop(held, null);
            t.setCornerRadius(held, 0);
        }
    }

    /**
     * Moves the place of an interrupted window from its task to the leash of the new transition,
     * as soon as launcher receives it and without waiting for the UI thread.
     */
    @BinderThread
    public static void restoreInterruptedWindow(RemoteAnimationTarget[] apps) {
        Snapshot snapshot = sInterrupted;
        sInterrupted = null;
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            if (snapshot != null && isRecent(snapshot.time)) {
                for (RemoteAnimationTarget app : apps) {
                    if (app.taskId == snapshot.track.mTaskId) {
                        snapshot.applyTo(t, app.leash);
                    }
                }
            }
            releaseHeldTask(t);
            t.apply();
        }
    }

    private static boolean isRecent(long time) {
        return SystemClock.uptimeMillis() - time < MAX_AGE_MS;
    }

    private record Snapshot(WindowTrack track, float[] matrix, Rect crop, float cornerRadius,
            long time) {

        void applyTo(SurfaceControl.Transaction t, SurfaceControl leash) {
            t.setMatrix(leash, matrix[Matrix.MSCALE_X], 0, 0, matrix[Matrix.MSCALE_Y]);
            t.setPosition(leash, matrix[Matrix.MTRANS_X], matrix[Matrix.MTRANS_Y]);
            t.setWindowCrop(leash, crop);
            t.setCornerRadius(leash, cornerRadius);
        }
    }

    /** Surfaces of a task that opens, and of the home task and the wallpaper under it. */
    public record OpeningTask(int taskId, SurfaceControl app, SurfaceControl home,
            @Nullable SurfaceControl wallpaper) {

        /** Releases the references to the surfaces, not the surfaces. */
        public void release() {
            app.release();
            home.release();
            if (wallpaper != null) {
                wallpaper.release();
            }
        }
    }

    /** Called when the animation of the window ends. */
    public void finish() {
        if (mInterrupted || mHeld != null) {
            return;
        }
        mFinished = true;
        sTracks.remove(this);
    }

    /** Takes over the window of the given task, or returns null if it is not being animated. */
    @Nullable
    public static Blend takeOver(int taskId) {
        for (int i = sTracks.size() - 1; i >= 0; i--) {
            WindowTrack track = sTracks.get(i);
            if (track.mTaskId != taskId) {
                continue;
            }
            sTracks.remove(i);
            track.mTakenOver = true;
            boolean isRecent = isRecent(track.mUpdateTime);
            Snapshot held = track.mHeld;
            if (held != null) {
                track.mMatrix.setValues(held.matrix);
                track.mCrop.set(held.crop);
                track.mCornerRadius = held.cornerRadius;
                track.mAlpha = 1;
            }
            if (track.mOnTakenOver != null) {
                track.mOnTakenOver.run();
            }
            return isRecent ? new Blend(track) : null;
        }
        return null;
    }

    /** Moves a window from the interrupted animation to the new one. */
    public static final class Blend {

        public static final long DURATION_MS = 250;

        private final WindowTrack mSource;
        private final float[] mFrom = new float[9];
        private final float[] mTo = new float[9];
        private long mStartTime;
        private float mWeight = 1;

        private Blend(WindowTrack source) {
            mSource = source;
        }

        /**
         * Replaces the values of the new animation with the blended ones.
         *
         * @return false once the new animation is on its own.
         */
        public boolean apply(Matrix matrix, Rect crop) {
            long now = SystemClock.uptimeMillis();
            if (mStartTime == 0) {
                mStartTime = now;
            }
            float t = Math.min(1f, (now - mStartTime) / (float) DURATION_MS);
            mWeight = 1 - t * t * (3 - 2 * t);
            if (mWeight <= 0) {
                return false;
            }
            mSource.mMatrix.getValues(mFrom);
            matrix.getValues(mTo);
            for (int i = 0; i < mTo.length; i++) {
                mTo[i] = lerp(mTo[i], mFrom[i]);
            }
            matrix.setValues(mTo);
            Rect from = mSource.mCrop;
            crop.set(Math.round(lerp(crop.left, from.left)), Math.round(lerp(crop.top, from.top)),
                    Math.round(lerp(crop.right, from.right)),
                    Math.round(lerp(crop.bottom, from.bottom)));
            return true;
        }

        /** Blends the corner radius with the weight of the last {@link #apply}. */
        public float blendCornerRadius(float cornerRadius) {
            return lerp(cornerRadius, mSource.mCornerRadius);
        }

        /** Blends the alpha with the weight of the last {@link #apply}. */
        public float blendAlpha(float alpha) {
            return lerp(alpha, mSource.mAlpha);
        }

        private float lerp(float to, float from) {
            return to + (from - to) * mWeight;
        }
    }
}
