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
package com.android.launcher3.uioverrides.touchcontrollers;

import static com.android.launcher3.AbstractFloatingView.TYPE_TOUCH_CONTROLLER_NO_INTERCEPT;
import static com.android.launcher3.util.VibratorWrapper.OVERVIEW_HAPTIC;

import android.content.Context;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;

import androidx.dynamicanimation.animation.FloatPropertyCompat;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

import com.android.launcher3.AbstractFloatingView;
import com.android.launcher3.Utilities;
import com.android.launcher3.util.TouchController;
import com.android.launcher3.util.VibratorWrapper;
import com.android.quickstep.orientation.RecentsPagedOrientationHandler;
import com.android.quickstep.util.VibrationConstants;
import com.android.quickstep.views.OverviewActionsView;
import com.android.quickstep.views.RecentsView;
import com.android.quickstep.views.RecentsViewContainer;
import com.android.quickstep.views.TaskContainer;
import com.android.quickstep.views.TaskView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Closes all the recent apps at once: press and hold the lower half of the current card to gather
 * every card in a stack, then swipe the stack up. Releasing it anywhere else spreads the cards.
 */
public class TaskStackTouchController<CONTAINER extends Context & RecentsViewContainer>
        implements TouchController {

    private static final int STATE_IDLE = 0;
    private static final int STATE_PRESSED = 1;
    private static final int STATE_HELD = 2;
    private static final int STATE_SPREADING = 3;
    private static final int STATE_CLEARING = 4;

    // Cards from this one on are hidden behind it.
    private static final int MAX_VISIBLE_DEPTH = 3;
    private static final float SCALE_STEP = 0.05f;
    private static final float HELD_SCALE = 0.97f;
    private static final float PEEK_DP = 12;
    // How much slower than the finger each card follows the one in front of it.
    private static final float LAG_STEP = 0.06f;
    private static final float DOWNWARD_RESISTANCE = 0.25f;

    private static final float CLEAR_DISTANCE_FRACTION = 0.25f;
    private static final float CLEAR_VELOCITY_DP = 500;
    private static final float MIN_EXIT_VELOCITY_DP = 1600;

    private static final float GATHER_STIFFNESS = 420;
    private static final float GATHER_DAMPING = 0.82f;
    private static final float EXIT_STIFFNESS = 260;

    private static final FloatPropertyCompat<TaskStackTouchController<?>> GATHER =
            new FloatPropertyCompat<>("gather") {
                @Override
                public float getValue(TaskStackTouchController<?> controller) {
                    return controller.mGather;
                }

                @Override
                public void setValue(TaskStackTouchController<?> controller, float value) {
                    controller.mGather = value;
                    controller.applyTransforms();
                }
            };

    private static final FloatPropertyCompat<TaskStackTouchController<?>> OFFSET =
            new FloatPropertyCompat<>("offset") {
                @Override
                public float getValue(TaskStackTouchController<?> controller) {
                    return controller.mOffset;
                }

                @Override
                public void setValue(TaskStackTouchController<?> controller, float value) {
                    controller.mOffset = value;
                    controller.applyTransforms();
                }
            };

    private final CONTAINER mContainer;
    private final TaskViewRecentsTouchContext mTouchContext;
    private final RecentsView<?, ?> mRecentsView;
    private final Runnable mLongPress = this::onLongPress;
    private final SpringAnimation mGatherSpring;
    private final SpringAnimation mOffsetSpring;
    private final Rect mTempRect = new Rect();
    private final float mTouchSlop;
    private final float mDensity;

    /** The cards from the front of the stack to the back, and their distance to the front one. */
    private final List<TaskView> mCards = new ArrayList<>();
    private final List<Float> mDistances = new ArrayList<>();

    private int mState = STATE_IDLE;
    private VelocityTracker mVelocityTracker;
    private float mDownX;
    private float mDownY;
    private float mLastY;
    private float mDragStartY;
    private int mPointerId;
    private float mGather;
    private float mOffset;
    private float mExitOffset;
    private float mClearOffset;
    private boolean mWillClear;

    public TaskStackTouchController(CONTAINER container, TaskViewRecentsTouchContext touchContext) {
        mContainer = container;
        mTouchContext = touchContext;
        mRecentsView = container.getOverviewPanel();
        mTouchSlop = ViewConfiguration.get(container).getScaledTouchSlop();
        mDensity = container.getResources().getDisplayMetrics().density;

        mGatherSpring = new SpringAnimation(this, GATHER).setSpring(new SpringForce(0)
                .setStiffness(GATHER_STIFFNESS).setDampingRatio(GATHER_DAMPING));
        mGatherSpring.setMinimumVisibleChange(0.001f);
        mGatherSpring.addEndListener((anim, canceled, value, velocity) -> onSpringEnd());
        mOffsetSpring = new SpringAnimation(this, OFFSET).setSpring(new SpringForce(0));
        mOffsetSpring.setMinimumVisibleChange(1);
        mOffsetSpring.addEndListener((anim, canceled, value, velocity) -> onSpringEnd());
    }

    @Override
    public boolean onControllerInterceptTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mPointerId = ev.getPointerId(0);
                if (mState == STATE_CLEARING) {
                    return true;
                }
                if (mState == STATE_SPREADING) {
                    // Catch the stack on its way back.
                    startDragging(ev.getY());
                    return true;
                }
                cancelPress();
                if (canStart(ev)) {
                    mState = STATE_PRESSED;
                    mDownX = ev.getX();
                    mDownY = ev.getY();
                    mLastY = mDownY;
                    mRecentsView.postDelayed(mLongPress, ViewConfiguration.getLongPressTimeout());
                }
                return false;
            case MotionEvent.ACTION_MOVE:
                if (mState == STATE_PRESSED && Math.hypot(ev.getX() - mDownX, ev.getY() - mDownY)
                        > mTouchSlop) {
                    cancelPress();
                } else if (mState == STATE_PRESSED) {
                    mLastY = ev.getY();
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                cancelPress();
                break;
        }
        return mState == STATE_HELD && onControllerTouchEvent(ev);
    }

    @Override
    public boolean onControllerTouchEvent(MotionEvent ev) {
        if (mState != STATE_HELD) {
            return mState == STATE_CLEARING;
        }
        mVelocityTracker.addMovement(ev);
        int pointerIndex = ev.findPointerIndex(mPointerId);
        if (pointerIndex < 0) {
            spread(0);
            return true;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                drag(ev.getY(pointerIndex) - mDragStartY);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (ev.getActionIndex() == pointerIndex) {
                    // Go on with another finger, from where the stack is.
                    int newIndex = pointerIndex == 0 ? 1 : 0;
                    mPointerId = ev.getPointerId(newIndex);
                    mDragStartY += ev.getY(newIndex) - ev.getY(pointerIndex);
                }
                break;
            case MotionEvent.ACTION_UP:
                mVelocityTracker.computeCurrentVelocity(1000);
                release(mVelocityTracker.getYVelocity(mPointerId));
                break;
            case MotionEvent.ACTION_CANCEL:
                spread(0);
                break;
        }
        return true;
    }

    private boolean canStart(MotionEvent ev) {
        if ((ev.getEdgeFlags() & Utilities.EDGE_NAV_BAR) != 0
                || !mTouchContext.isRecentsInteractive() || mTouchContext.isRecentsModal()
                || !mRecentsView.canStackTasks()
                || mRecentsView.getPagedOrientationHandler()
                        != RecentsPagedOrientationHandler.PORTRAIT
                || AbstractFloatingView.getTopOpenViewWithType(
                        mContainer, TYPE_TOUCH_CONTROLLER_NO_INTERCEPT) != null) {
            return false;
        }
        TaskView current = mRecentsView.getCurrentPageTaskView();
        if (current == null || !mRecentsView.isTaskInExpectedScrollPosition(current)) {
            return false;
        }
        mContainer.getDragLayer().getDescendantRectRelativeToSelf(current, mTempRect);
        mTempRect.top = mTempRect.centerY();
        return mTempRect.contains((int) ev.getX(), (int) ev.getY());
    }

    private void cancelPress() {
        if (mState == STATE_PRESSED) {
            mRecentsView.removeCallbacks(mLongPress);
            mState = STATE_IDLE;
        }
    }

    private void onLongPress() {
        TaskView current = mRecentsView.getCurrentPageTaskView();
        if (mState != STATE_PRESSED || current == null || !mRecentsView.canStackTasks()) {
            mState = STATE_IDLE;
            return;
        }
        mState = STATE_HELD;
        VibratorWrapper.INSTANCE.get(mContainer).vibrate(OVERVIEW_HAPTIC);

        mCards.clear();
        mDistances.clear();
        for (TaskView taskView : mRecentsView.getTaskViews()) {
            mCards.add(taskView);
        }
        int currentIndex = mRecentsView.indexOfChild(current);
        mCards.sort(Comparator.comparingInt(
                card -> Math.abs(mRecentsView.indexOfChild(card) - currentIndex)));
        for (TaskView card : mCards) {
            mDistances.add(current.getX() - card.getX());
        }
        mContainer.getDragLayer().getDescendantRectRelativeToSelf(current, mTempRect);
        mExitOffset = -(mTempRect.bottom + PEEK_DP * mDensity);
        mClearOffset = -mTempRect.height() * CLEAR_DISTANCE_FRACTION;
        mOffset = 0;
        mDragStartY = mLastY;
        mWillClear = false;
        recycleVelocityTracker();
        mVelocityTracker = VelocityTracker.obtain();

        // The current card may still be the live window of the app: draw all of them as views.
        mRecentsView.switchToScreenshot(() -> mRecentsView.finishRecentsAnimation(
                true /* toRecents */, false /* shouldPip */, this::gather));
    }

    private void gather() {
        if (mState == STATE_HELD) {
            mGatherSpring.animateToFinalPosition(1);
        }
    }

    private void startDragging(float y) {
        mState = STATE_HELD;
        recycleVelocityTracker();
        mVelocityTracker = VelocityTracker.obtain();
        mOffsetSpring.cancel();
        mDragStartY = y - mOffset;
        mWillClear = false;
        gather();
    }

    private void drag(float displacement) {
        OFFSET.setValue(this, displacement < 0 ? displacement : displacement * DOWNWARD_RESISTANCE);
        boolean willClear = mOffset < mClearOffset;
        if (willClear != mWillClear) {
            mWillClear = willClear;
            VibratorWrapper.INSTANCE.get(mContainer).vibrate(
                    TaskViewTouchControllerDeprecated.TASK_DISMISS_VIBRATION_PRIMITIVE,
                    TaskViewTouchControllerDeprecated.TASK_DISMISS_VIBRATION_PRIMITIVE_SCALE,
                    VibrationConstants.EFFECT_TEXTURE_TICK);
        }
    }

    private void release(float velocity) {
        boolean flingUp = velocity < -CLEAR_VELOCITY_DP * mDensity;
        boolean flingDown = velocity > CLEAR_VELOCITY_DP * mDensity;
        if (mOffset < 0 && (flingUp || (mWillClear && !flingDown))) {
            clear(velocity);
        } else {
            spread(velocity);
        }
    }

    private void spread(float velocity) {
        mState = STATE_SPREADING;
        recycleVelocityTracker();
        mOffsetSpring.getSpring().setStiffness(GATHER_STIFFNESS).setDampingRatio(GATHER_DAMPING);
        mOffsetSpring.setStartVelocity(velocity);
        mOffsetSpring.animateToFinalPosition(0);
        mGatherSpring.animateToFinalPosition(0);
        onSpringEnd();
    }

    private void clear(float velocity) {
        mState = STATE_CLEARING;
        recycleVelocityTracker();
        mOffsetSpring.getSpring().setStiffness(EXIT_STIFFNESS)
                .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY);
        mOffsetSpring.setStartVelocity(Math.min(velocity, -MIN_EXIT_VELOCITY_DP * mDensity));
        // Aim further than needed, so that the stack does not brake at the edge of the screen.
        mOffsetSpring.animateToFinalPosition(mExitOffset * 1.5f);
    }

    private void onSpringEnd() {
        if (mGatherSpring.isRunning() || mOffsetSpring.isRunning()) {
            return;
        }
        if (mState == STATE_CLEARING) {
            onCleared();
        } else if (mState == STATE_SPREADING) {
            reset();
        }
    }

    private void onCleared() {
        // Out of STATE_CLEARING first: canceling the springs calls back to onSpringEnd.
        mState = STATE_IDLE;
        mGatherSpring.cancel();
        mOffsetSpring.cancel();
        mRecentsView.removeAllTasks();
        reset();
    }

    private void reset() {
        mState = STATE_IDLE;
        mGather = 0;
        mOffset = 0;
        applyTransforms();
        for (TaskView card : mCards) {
            card.setTranslationZ(0);
        }
        mCards.clear();
        mDistances.clear();
    }

    private void applyTransforms() {
        float spread = 1 - Utilities.boundToRange(mGather, 0, 1);
        for (int i = 0; i < mCards.size(); i++) {
            TaskView card = mCards.get(i);
            int depth = Math.min(i, MAX_VISIBLE_DEPTH);
            float scale = HELD_SCALE - SCALE_STEP * depth;
            float peek = card.getHeight() * SCALE_STEP * depth / 2 + PEEK_DP * mDensity * depth;
            card.getPrimaryDismissTranslationProperty().set(card, mDistances.get(i) * mGather);
            card.getSecondaryDismissTranslationProperty().set(card,
                    mOffset * (1 - LAG_STEP * depth) - peek * mGather);
            TaskView.DISMISS_SCALE.set(card, Utilities.mapRange(mGather, 1, scale));
            card.setTranslationZ((mCards.size() - i) * 0.01f);
            if (i > 0) {
                // Only the icon of the front card shows, the others would pile up behind it.
                for (TaskContainer container : card.getTaskContainers()) {
                    container.getIconView().setContentAlpha(spread);
                }
            }
        }
        OverviewActionsView<?> actionsView = mContainer.getActionsView();
        if (actionsView != null) {
            actionsView.getShareTargetAlpha().updateValue(spread);
        }
        // The last card trails behind the first one: wait for it.
        if (mState == STATE_CLEARING
                && mOffset * (1 - LAG_STEP * MAX_VISIBLE_DEPTH) <= mExitOffset) {
            mRecentsView.post(() -> {
                if (mState == STATE_CLEARING) {
                    onCleared();
                }
            });
        }
    }

    private void recycleVelocityTracker() {
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
    }
}
