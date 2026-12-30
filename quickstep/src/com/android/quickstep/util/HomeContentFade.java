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

import static com.android.launcher3.LauncherState.BACKGROUND_APP;
import static com.android.launcher3.LauncherState.NORMAL;
import static com.android.launcher3.LauncherState.OVERVIEW;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import com.android.launcher3.CellLayout;
import com.android.launcher3.LauncherState;
import com.android.launcher3.statemanager.StateManager.StateListener;
import com.android.launcher3.uioverrides.QuickstepLauncher;

import java.util.ArrayList;

/**
 * Fades the icons of home out when a gesture interrupts the opening of an app. They are still seen
 * around its window, and the state of the gesture hides them at once.
 */
@UiThread
public final class HomeContentFade extends AnimatorListenerAdapter
        implements StateListener<LauncherState>, ValueAnimator.AnimatorUpdateListener {

    private static final long DURATION_MS = 180;
    /** Time for the next animation to take the alpha of a fade that its state has canceled. */
    private static final long MAX_CANCELED_AGE_MS = 100;

    @Nullable
    private static HomeContentFade sRunning;
    private static float sCanceledAlpha;
    private static long sCanceledTime = -MAX_CANCELED_AGE_MS;

    private final QuickstepLauncher mLauncher;
    private final ArrayList<Item> mItems = new ArrayList<>();
    private final ValueAnimator mAnimator = ValueAnimator.ofFloat(1, 0).setDuration(DURATION_MS);
    private boolean mCanceled;

    private HomeContentFade(QuickstepLauncher launcher) {
        mLauncher = launcher;
        launcher.getWorkspace().forEachVisiblePage(
                page -> mItems.add(new Item(((CellLayout) page).getShortcutsAndWidgets())));
        mItems.add(new Item(launcher.getWorkspace()));
        mItems.add(new Item(launcher.getHotseat()));
        mItems.add(new Item(launcher.getWorkspace().getPageIndicator()));
    }

    /** Runs a change to the state of the gesture, fading home out if it is still seen. */
    public static void run(QuickstepLauncher launcher, Runnable stateChange) {
        takeOverAlpha();
        if (!launcher.isInState(NORMAL) || !WindowTrack.isWindowMoving()) {
            stateChange.run();
            return;
        }
        HomeContentFade fade = new HomeContentFade(launcher);
        stateChange.run();
        fade.start();
    }

    /** Stops the fade and returns the alpha that the icons had, or 0 if it was not running. */
    public static float takeOverAlpha() {
        if (sRunning != null) {
            sRunning.mAnimator.cancel();
        }
        boolean isRecent = SystemClock.uptimeMillis() - sCanceledTime < MAX_CANCELED_AGE_MS;
        sCanceledTime = -MAX_CANCELED_AGE_MS;
        return isRecent ? sCanceledAlpha : 0;
    }

    private void start() {
        sRunning = this;
        mItems.forEach(Item::readTarget);
        mLauncher.getStateManager().addStateListener(this);
        mAnimator.addUpdateListener(this);
        mAnimator.addListener(this);
        mAnimator.start();
    }

    @Override
    public void onAnimationUpdate(ValueAnimator animator) {
        float weight = (float) animator.getAnimatedValue();
        mItems.forEach(item -> item.apply(weight));
    }

    @Override
    public void onStateTransitionStart(LauncherState toState) {
        if (toState != BACKGROUND_APP && toState != OVERVIEW) {
            mAnimator.cancel();
        }
    }

    @Override
    public void onAnimationCancel(Animator animation) {
        mCanceled = true;
        sCanceledAlpha = (float) mAnimator.getAnimatedValue();
        sCanceledTime = SystemClock.uptimeMillis();
    }

    @Override
    public void onAnimationEnd(Animator animation) {
        mLauncher.getStateManager().removeStateListener(this);
        if (sRunning == this) {
            sRunning = null;
        }
        mItems.forEach(Item::resetPlace);
        if (!mCanceled) {
            // Otherwise the next state takes the alpha and the visibility from here.
            mItems.forEach(Item::resetVisibility);
        }
    }

    /** A view that fades out, if it has to, without the place that the state gives it. */
    private static final class Item {

        private final View mView;
        private final float mFromAlpha;
        private final float mFromScale;
        private final float mFromTranslationX;
        private final float mFromTranslationY;
        private float mToAlpha;
        private int mToVisibility;
        private float mToScale;
        private float mToTranslationX;
        private float mToTranslationY;

        Item(View view) {
            mView = view;
            mFromAlpha = view.getVisibility() == View.VISIBLE ? view.getAlpha() : 0;
            mFromScale = view.getScaleX();
            mFromTranslationX = view.getTranslationX();
            mFromTranslationY = view.getTranslationY();
        }

        void readTarget() {
            mToAlpha = mView.getAlpha();
            mToVisibility = mView.getVisibility();
            if (mFromAlpha > 0) {
                mView.setVisibility(View.VISIBLE);
            }
            mToScale = mView.getScaleX();
            mToTranslationX = mView.getTranslationX();
            mToTranslationY = mView.getTranslationY();
        }

        void apply(float weight) {
            setPlace(mFromScale, mFromTranslationX, mFromTranslationY);
            if (mFromAlpha != mToAlpha) {
                mView.setAlpha(mToAlpha + (mFromAlpha - mToAlpha) * weight);
            }
        }

        void resetPlace() {
            setPlace(mToScale, mToTranslationX, mToTranslationY);
        }

        void resetVisibility() {
            mView.setVisibility(mToVisibility);
        }

        private void setPlace(float scale, float translationX, float translationY) {
            mView.setScaleX(scale);
            mView.setScaleY(scale);
            mView.setTranslationX(translationX);
            mView.setTranslationY(translationY);
        }
    }
}
