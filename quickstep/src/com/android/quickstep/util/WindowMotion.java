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

import android.view.animation.Interpolator;

/** Shape and pace of the windows that fly between an icon and the full screen. */
public final class WindowMotion {

    /** Relative to the shortest side of the window: almost a pill. */
    private static final float FLIGHT_RADIUS = 0.46f;
    /** Part of the size that the window loses while its corners go from the screen's to a pill. */
    private static final float ROUNDING_RANGE = 0.2f;
    /** Part of the closing animation that takes the radius of the gesture to that of the flight. */
    private static final float ROUNDING_PROGRESS = 0.2f;

    private static final float SPRING = 7.2f;

    /** Critically damped spring: the window leaves the icon at once and settles softly. */
    public static final Interpolator OPENING = t -> spring(t) / spring(1);

    private static float spring(float t) {
        return 1 - (1 + SPRING * t) * (float) Math.exp(-SPRING * t);
    }

    /**
     * @param size shortest side of the window
     * @param fullSize the same for the full screen
     * @param fullRadius radius of the corners of the screen
     */
    public static float getRadius(float size, float fullSize, float fullRadius) {
        float t = Math.max(0, Math.min(1, (1 - size / fullSize) / ROUNDING_RANGE));
        t = t * t * (3 - 2 * t);
        return fullRadius + (size * FLIGHT_RADIUS - fullRadius) * t;
    }

    /** The same for a window that starts closing with startRadius. */
    public static float getClosingRadius(float size, float fullSize, float startRadius,
            float progress) {
        float t = Math.max(0, Math.min(1, progress / ROUNDING_PROGRESS));
        return startRadius + (getRadius(size, fullSize, startRadius) - startRadius) * t;
    }

    private WindowMotion() {}
}
