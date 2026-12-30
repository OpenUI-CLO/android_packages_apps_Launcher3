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

import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.RemoteAnimationTarget;
import android.view.SurfaceControl;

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

    private static final ArrayList<WindowTrack> sTracks = new ArrayList<>();

    /** Window of the last animation that was interrupted, for the binder thread. */
    @Nullable
    private static volatile Snapshot sInterrupted;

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
        if (mFinished || mTaskId == -1 || (mTakenOver && mOnTakenOver != null)) {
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
    }

    /** Called when the animation of the window is canceled: the window stays where it is. */
    public void interrupt() {
        if (mUpdateTime == 0 || mFinished) {
            return;
        }
        mInterrupted = true;
        float[] matrix = new float[9];
        mMatrix.getValues(matrix);
        sInterrupted = new Snapshot(mTaskId, matrix, new Rect(mCrop), mCornerRadius, mUpdateTime);
    }

    /** Whether an animation has just been interrupted, so another one is about to start. */
    public static boolean hasInterruptedWindow() {
        Snapshot snapshot = sInterrupted;
        return snapshot != null && isRecent(snapshot.time);
    }

    /**
     * Puts the window of an interrupted animation back in its place as soon as launcher receives
     * it again. Otherwise it is seen in full screen until the UI thread draws the next animation.
     */
    @BinderThread
    public static void restoreInterruptedWindow(RemoteAnimationTarget[] apps) {
        Snapshot snapshot = sInterrupted;
        sInterrupted = null;
        if (snapshot == null || !isRecent(snapshot.time) || apps.length != 1
                || apps[0].taskId != snapshot.taskId) {
            return;
        }
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setMatrix(apps[0].leash, snapshot.matrix[Matrix.MSCALE_X], 0, 0,
                    snapshot.matrix[Matrix.MSCALE_Y]);
            t.setPosition(apps[0].leash, snapshot.matrix[Matrix.MTRANS_X],
                    snapshot.matrix[Matrix.MTRANS_Y]);
            t.setWindowCrop(apps[0].leash, snapshot.crop);
            t.setCornerRadius(apps[0].leash, snapshot.cornerRadius);
            t.apply();
        }
    }

    private static boolean isRecent(long time) {
        return SystemClock.uptimeMillis() - time < MAX_AGE_MS;
    }

    private record Snapshot(int taskId, float[] matrix, Rect crop, float cornerRadius,
            long time) {}

    /** Called when the animation of the window ends. */
    public void finish() {
        if (mInterrupted) {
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
