package com.mja.reyamf.xposed;

/** Reports one window per callback: the app package and its state (0 visible, 1 minimized, 2 background). */
interface IWindowStateCallback {
    void onWindowState(String packageName, int state);

    void onFinished();
}
