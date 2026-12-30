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

    @Nullable
    private static HomeContentFade sRunning;

    private final QuickstepLauncher mLauncher;
    private final ArrayList<Item> mItems = new ArrayList<>();
    private final ValueAnimator mAnimator = ValueAnimator.ofFloat(1, 0).setDuration(DURATION_MS);
    private boolean mCanceled;

    private HomeContentFade(QuickstepLauncher launcher) {
        mLauncher = launcher;
        launcher.getWorkspace().forEachVisiblePage(
                page -> mItems.add(new Item(((CellLayout) page).getShortcutsAndWidgets())));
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
        HomeContentFade fade = sRunning;
        if (fade == null) {
            return 0;
        }
        float alpha = (float) fade.mAnimator.getAnimatedValue();
        fade.mAnimator.cancel();
        return alpha;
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
    }

    @Override
    public void onAnimationEnd(Animator animation) {
        mLauncher.getStateManager().removeStateListener(this);
        if (sRunning == this) {
            sRunning = null;
        }
        if (mCanceled) {
            // The next state takes the alpha from here.
            mItems.forEach(Item::resetScale);
        }
    }

    private static final class Item {

        private final View mView;
        private final float mFromAlpha;
        private final float mFromScale;
        private float mToAlpha;
        private float mToScale;

        Item(View view) {
            mView = view;
            mFromAlpha = view.getAlpha();
            mFromScale = view.getScaleX();
        }

        void readTarget() {
            mToAlpha = mView.getAlpha();
            mToScale = mView.getScaleX();
        }

        void apply(float weight) {
            mView.setAlpha(mToAlpha + (mFromAlpha - mToAlpha) * weight);
            setScale(mToScale + (mFromScale - mToScale) * weight);
        }

        void resetScale() {
            setScale(mToScale);
        }

        private void setScale(float scale) {
            mView.setScaleX(scale);
            mView.setScaleY(scale);
        }
    }
}
