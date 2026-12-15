package com.lunarstar.qprodockprox;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "QProDockProx";
    private static final String ACTION_PROX_CLOSE = "com.oculus.vrpowermanager.prox_close";
    private static final String ACTION_AUTOMATION_DISABLE = "com.oculus.vrpowermanager.automation_disable";
    private static final long DOCK_FAST_SLEEP_MS = 5000L;

    private static volatile Object sReceiver = null;
    private static volatile boolean sRestoreProxOnUndock = false;
    private static volatile boolean sInternalDispatch = false;
    private static volatile int sMsgAutosleepExpired = 4;
    private static volatile Runnable sPendingFastSleep = null;

    private static void log(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log("[" + TAG + "] " + msg);
    }

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        Class<?> vrpmCls = XposedHelpers.findClassIfExists(
                "oculus.internal.VrPowerManagerService", lpparam.classLoader);
        Class<?> receiverCls = XposedHelpers.findClassIfExists(
                "oculus.internal.VrPowerManagerService$1", lpparam.classLoader);
        Class<?> dockstateCls = XposedHelpers.findClassIfExists(
                "oculus.internal.DockstateNotifier$NewDockstate", lpparam.classLoader);
        Class<?> docktypeCls = XposedHelpers.findClassIfExists(
                "oculus.internal.DockstateNotifier$NewDocktype", lpparam.classLoader);

        if (vrpmCls == null || receiverCls == null) {
            log("VrPowerManagerService classes not found in android classloader");
            return;
        }

        log("Target process detected: android (VrPowerManagerService found)");

        try {
            java.lang.reflect.Field f = vrpmCls.getDeclaredField("MSG_AUTOSLEEP_TIMER_EXPIRED");
            f.setAccessible(true);
            sMsgAutosleepExpired = f.getInt(null);
        } catch (Throwable t) {
            sMsgAutosleepExpired = 4;
        }

        // 1. Capture the BroadcastReceiver instance on creation
        XposedHelpers.findAndHookConstructor(receiverCls, vrpmCls, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                sReceiver = param.thisObject;
                log("Captured VrPowerManagerService$1 BroadcastReceiver");
            }
        });

        // 2. Intercept prox_close while docked; track Singularity's desired state
        XposedHelpers.findAndHookMethod(receiverCls, "onReceive",
                Context.class, Intent.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        sReceiver = param.thisObject;
                        if (sInternalDispatch) {
                            return;
                        }
                        Intent intent = (Intent) param.args[1];
                        if (intent == null) {
                            return;
                        }
                        String action = intent.getAction();
                        Object vrpm = XposedHelpers.getObjectField(param.thisObject, "this$0");
                        boolean docked = XposedHelpers.getBooleanField(vrpm, "mDocked");

                        if (ACTION_PROX_CLOSE.equals(action)) {
                            if (docked) {
                                sRestoreProxOnUndock = true;
                                log("Blocked prox_close while docked (will restore on undock)");
                                param.setResult(null);
                            } else {
                                sRestoreProxOnUndock = false;
                            }
                        } else if (ACTION_AUTOMATION_DISABLE.equals(action)) {
                            // External automation_disable (e.g. user turned off Singularity toggle)
                            if (!docked) {
                                sRestoreProxOnUndock = false;
                            }
                        }
                    }
                });

        // 3. React to dock state transitions on VrPowerManagerService's mMainHandler
        if (dockstateCls != null && docktypeCls != null) {
            XposedHelpers.findAndHookMethod(vrpmCls, "onDockstateChanged",
                    dockstateCls, docktypeCls, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            final Object vrpm = param.thisObject;
                            final boolean docked = "DOCKED".equals(String.valueOf(param.args[0]));
                            Handler handler = (Handler) XposedHelpers.getObjectField(vrpm, "mMainHandler");
                            if (handler == null) {
                                return;
                            }
                            handler.post(() -> handleDockTransition(vrpm, handler, docked));
                        }
                    });
            log("Successfully hooked VrPowerManagerService.onDockstateChanged()");
        } else {
            log("Warning: DockstateNotifier classes not found");
        }

        // 4. Restore prox_close only when the headset is actually mounted (worn) while undocked
        XposedHelpers.findAndHookMethod(vrpmCls, "onMountStateChanged",
                boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        boolean mounted = (Boolean) param.args[0];
                        if (!mounted || !sRestoreProxOnUndock || sInternalDispatch) {
                            return;
                        }
                        final Object vrpm = param.thisObject;
                        boolean docked = XposedHelpers.getBooleanField(vrpm, "mDocked");
                        if (docked) {
                            return;
                        }
                        Handler handler = (Handler) XposedHelpers.getObjectField(vrpm, "mMainHandler");
                        if (handler == null) {
                            return;
                        }
                        handler.post(() -> {
                            try {
                                if (!sRestoreProxOnUndock || XposedHelpers.getBooleanField(vrpm, "mDocked")) {
                                    return;
                                }
                                Object receiver = sReceiver;
                                Context ctx = getVrpmContext(vrpm);
                                if (receiver == null || ctx == null) {
                                    return;
                                }
                                sRestoreProxOnUndock = false;
                                log("Headset mounted while undocked -> restoring VirtualProxState=CLOSE (prox_close)");
                                dispatchInternal(receiver, ctx, ACTION_PROX_CLOSE);
                            } catch (Throwable t) {
                                log("Error restoring prox_close on mount: " + t.getMessage());
                            }
                        });
                    }
                });
        log("Successfully hooked VrPowerManagerService.onMountStateChanged(boolean)");

        log("All QProDockProx hooks installed!");
    }

    private static void handleDockTransition(Object vrpm, Handler handler, boolean docked) {
        if (sPendingFastSleep != null) {
            handler.removeCallbacks(sPendingFastSleep);
            sPendingFastSleep = null;
        }

        if (docked) {
            Object receiver = sReceiver;
            Context ctx = getVrpmContext(vrpm);
            Object proxStateObj = XposedHelpers.getObjectField(vrpm, "mVirtualProxState");
            String proxState = String.valueOf(proxStateObj);

            if ("CLOSE".equals(proxState)) {
                if (receiver != null && ctx != null) {
                    sRestoreProxOnUndock = true;
                    log("Headset docked while VirtualProxState=CLOSE -> re-enabling real prox sensor (automation_disable)");
                    dispatchInternal(receiver, ctx, ACTION_AUTOMATION_DISABLE);
                } else {
                    log("Dock transition (docked=true) skipped automation_disable: receiver not yet captured");
                }
            }

            // Shorten the AutoSleepTime timer while docked (after state machine settles)
            Runnable fastSleep = () -> {
                sPendingFastSleep = null;
                try {
                    boolean stillDocked = XposedHelpers.getBooleanField(vrpm, "mDocked");
                    if (stillDocked && handler.hasMessages(sMsgAutosleepExpired)) {
                        handler.removeMessages(sMsgAutosleepExpired);
                        handler.sendEmptyMessageDelayed(sMsgAutosleepExpired, DOCK_FAST_SLEEP_MS);
                        log("Shortened autosleep timer while docked -> " + DOCK_FAST_SLEEP_MS + "ms");
                    }
                } catch (Throwable t) {
                    log("Error shortening autosleep timer: " + t.getMessage());
                }
            };
            sPendingFastSleep = fastSleep;
            handler.postDelayed(fastSleep, 250L);
        } else {
            if (sRestoreProxOnUndock) {
                log("Headset undocked -> keeping real prox sensor active until headset is actually mounted");
            }
        }
    }

    private static Context getVrpmContext(Object vrpm) {
        try {
            return (Context) XposedHelpers.callMethod(vrpm, "getContext");
        } catch (Throwable t) {
            try {
                return (Context) XposedHelpers.getObjectField(vrpm, "mContext");
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static void dispatchInternal(Object receiver, Context ctx, String action) {
        sInternalDispatch = true;
        try {
            XposedHelpers.callMethod(receiver, "onReceive", ctx, new Intent(action));
        } catch (Throwable t) {
            log("Error dispatching " + action + ": " + t.getMessage());
        } finally {
            sInternalDispatch = false;
        }
    }
}
