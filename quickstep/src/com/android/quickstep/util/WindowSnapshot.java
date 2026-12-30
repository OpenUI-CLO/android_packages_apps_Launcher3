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

import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;
import static com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewRootImpl;

import androidx.annotation.Nullable;
import androidx.annotation.UiThread;
import androidx.annotation.WorkerThread;

import com.android.systemui.shared.recents.model.ThumbnailData;
import com.android.systemui.shared.system.ActivityManagerWrapper;

import java.util.function.Consumer;

/**
 * Picture of the window of an app in a surface of launcher. It replaces the window while it closes,
 * so that the system transition can finish right away: launcher is ready for the next app, and any
 * number of windows can be on their way home at the same time.
 */
@UiThread
public final class WindowSnapshot {

    // Above the window of launcher and the scrim of the back gesture.
    private static final int BASE_LAYER = 2;
    private static int sLastLayer = BASE_LAYER;

    private final SurfaceControl mLeash;
    private final SurfaceControl mSurface;
    private final SurfaceTransactionApplier mApplier;
    @Nullable
    private Runnable mOnShown;
    private boolean mReleased;

    /** Takes a picture of the task, null if its content can not be captured. */
    public static void capture(int taskId, Consumer<Content> callback) {
        UI_HELPER_EXECUTOR.execute(() -> {
            Content content = captureInBackground(taskId);
            MAIN_EXECUTOR.getHandler().postAtFrontOfQueue(() -> callback.accept(content));
        });
    }

    @WorkerThread
    @Nullable
    private static Content captureInBackground(int taskId) {
        ThumbnailData data = ActivityManagerWrapper.getInstance().takeTaskThumbnail(taskId);
        Bitmap bitmap = data.getThumbnail();
        if (bitmap == null || !data.isRealSnapshot || data.isTranslucent() || data.scale <= 0
                || bitmap.getConfig() != Bitmap.Config.HARDWARE) {
            return null;
        }
        return new Content(bitmap.getHardwareBuffer(), bitmap.getColorSpace(), data.scale,
                data.rotation);
    }

    /** What the window was showing. */
    public record Content(HardwareBuffer buffer, @Nullable ColorSpace colorSpace, float scale,
            int rotation) {

        /** To be called if no {@link WindowSnapshot} is created with it. */
        public void close() {
            buffer.close();
        }
    }

    /**
     * @param onShown called once the picture is on the screen, and the window is not needed.
     * @return null if launcher has no surface to show the picture in.
     */
    @Nullable
    public static WindowSnapshot create(View launcherView, Content content, Runnable onShown) {
        ViewRootImpl root = launcherView.getViewRootImpl();
        if (root == null || !root.getSurfaceControl().isValid()
                || launcherView.getDisplay().getRotation() != content.rotation) {
            content.buffer.close();
            return null;
        }
        return new WindowSnapshot(launcherView, root.getSurfaceControl(), content, onShown);
    }

    private WindowSnapshot(View launcherView, SurfaceControl parent, Content content,
            Runnable onShown) {
        mOnShown = onShown;
        mApplier = new SurfaceTransactionApplier(launcherView);
        mLeash = new SurfaceControl.Builder()
                .setName("Closing window")
                .setCallsite("WindowSnapshot")
                .setContainerLayer()
                .setHidden(true)
                .setParent(parent)
                .build();
        mSurface = new SurfaceControl.Builder()
                .setName("Closing window snapshot")
                .setCallsite("WindowSnapshot")
                .setBLASTLayer()
                .setHidden(false)
                .setParent(mLeash)
                .build();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setLayer(mLeash, ++sLastLayer);
            t.setBuffer(mSurface, content.buffer);
            if (content.colorSpace != null) {
                t.setColorSpace(mSurface, content.colorSpace);
            }
            t.setMatrix(mSurface, 1 / content.scale, 0, 0, 1 / content.scale);
            t.apply();
        }
        content.buffer.close();
    }

    /**
     * Moves the picture, with the same values that the leash of the window would get.
     *
     * @param windowTransaction hides the window in the frame that shows the picture.
     */
    public void update(@Nullable SurfaceTransaction windowTransaction, Matrix matrix, Rect crop,
            float alpha, float cornerRadius) {
        if (mReleased) {
            return;
        }
        SurfaceTransaction transaction =
                windowTransaction != null ? windowTransaction : new SurfaceTransaction();
        transaction.forSurface(mLeash)
                .setMatrix(matrix)
                .setWindowCrop(crop)
                .setAlpha(alpha)
                .setCornerRadius(cornerRadius)
                .setShow();
        if (mOnShown != null) {
            transaction.getTransaction().addTransactionCommittedListener(MAIN_EXECUTOR, mOnShown::run);
            mOnShown = null;
        }
        mApplier.scheduleApply(transaction);
    }

    /** Whether {@link #update} still has to hide the window. */
    public boolean isFirstUpdate() {
        return mOnShown != null;
    }

    /** Removes the picture with the next frame of launcher. */
    public void release() {
        if (mReleased) {
            return;
        }
        mReleased = true;
        SurfaceTransaction transaction = new SurfaceTransaction();
        transaction.getTransaction().remove(mSurface).remove(mLeash);
        mApplier.scheduleApply(transaction);
    }
}
