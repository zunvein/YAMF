package com.mja.reyamf.xposed;

import com.mja.reyamf.xposed.IOpenCountListener;
import com.mja.reyamf.common.model.AppInfo;
import com.mja.reyamf.xposed.IAppListCallback;
import com.mja.reyamf.xposed.IAppIconCallback;
import com.mja.reyamf.xposed.IWindowClient;
import com.mja.reyamf.xposed.IWindowStateCallback;
import android.view.Surface;
import android.view.MotionEvent;

interface IYAMFManager {
    String getVersionName();

    int getVersionCode();

    int getUid();

    void createWindow();

    long getBuildTime();

    String getConfigJson();

    void updateConfig(String newConfig);

    void registerOpenCountListener(IOpenCountListener iOpenCountListener);

    void unregisterOpenCountListener(IOpenCountListener iOpenCountListener);

    void currentToWindow();

    void resetAllWindow();

    List<AppInfo> getAppList();

    void createWindowUserspace(in AppInfo appInfo);

    void getAppListAsync(IAppListCallback callback);

    void getAppIcon(IAppIconCallback callback, in AppInfo appInfo);

    void collapseStatusBarPanel();

    void registerWindowClient(IWindowClient client);

    void unregisterWindowClient(IWindowClient client);

    void setWindowSurface(int displayId, in @nullable Surface surface);

    void resizeVirtualDisplay(int displayId, int width, int height, int dpi);

    void injectMotionEvent(int displayId, in MotionEvent event);

    void injectKeyEvent(int displayId, int keyCode);

    void moveToFullscreen(int displayId);

    void destroyWindow(int displayId);

    /**
     * Parks the app task on this display in the background: the activity stops drawing while
     * its process and any media service keep running. The task is remembered for restoreTask.
     */
    void backgroundTask(int displayId);

    /** Brings a parked task back to the front so the same activity resumes in place. */
    void restoreTask(int displayId);

    /** 0 = visible, 1 = minimized (still rendering), 2 = parked in the background. */
    void setWindowState(int displayId, int state);

    /** Reports every window's package and state, then onFinished. */
    void getWindowStates(IWindowStateCallback callback);

    void windowMovedToTop(int displayId);

    /**
     * Shows the keyboard for the window on this display: switches the display's IME policy to
     * LOCAL and asks the input method service to show input for the display's focused window.
     */
    void showKeyboard(int displayId);

    /**
     * One line from the window process. This ROM keeps no logcat for the app uid, so the
     * rotation path mirrors itself into the module's file log through this call.
     */
    oneway void logLine(String line);
}
