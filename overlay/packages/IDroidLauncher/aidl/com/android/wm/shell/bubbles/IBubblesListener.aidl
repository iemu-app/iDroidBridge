// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.bubbles;

import android.os.Bundle;

/**
 * WM Shell's bubble bar listener (.../bubbles/IBubblesListener.aidl), whose
 * calls carry no ids there: the first is code 0. The calls left out (the
 * bar's location animated, a drop target shown) go unanswered, as one-way
 * calls may.
 */
oneway interface IBubblesListener {
    void onBubbleStateChange(in Bundle update) = 0;
}
