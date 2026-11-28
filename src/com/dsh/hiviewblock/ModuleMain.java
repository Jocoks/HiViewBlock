package com.dsh.hiviewblock;

import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInstaller.SessionInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

/**
 * HiViewBlock - keeps Honor's HiView components dead and un-updatable.
 *
 * <p><b>Blocking execution (system_server, AMS level)</b>: hooks two groups of
 * {@code startProcessLocked} on {@code com.android.server.am.ProcessList}:
 * <ul>
 *   <li>The entry point {@code startProcessLocked(String processName, ApplicationInfo, ...)}:
 *       returns null for blocked packages. This is the framework's own "refuse to start"
 *       branch (it also returns null when the PCC uid is not allowed or the process is marked
 *       bad), and every caller in this ROM handles it as "failed to start".</li>
 *   <li>The record-based overloads {@code startProcessLocked(ProcessRecord, ...)}: these are
 *       used when AMS restarts services after a process death, when {@code finishBooting}
 *       starts on-hold processes, and when {@code attachApplicationLocked} catches up.
 *       They never go through the entry point above. For those, boolean overloads return
 *       false and void overloads do not run at all; all call sites ignore the result, so no
 *       pendingStart flag or start timeout is left behind.</li>
 * </ul>
 * The process is never forked, so the kill-and-restart loop cannot happen in the first place.
 *
 * <p><b>Blocking execution (inside the target process, fallback)</b>: if the AMS-level hooks
 * ever miss (class or method signature changes), the process is killed as soon as the module
 * is injected ({@link #onModuleLoaded}), so no application code runs.
 *
 * <p><b>Blocking updates</b>: inside the installers (system app updater / App Market /
 * package installer):
 * <ul>
 *   <li>{@code PackageManager.getPackageArchiveInfo} returns null for the blocked packages,
 *       so the installer treats the APK as invalid and aborts;</li>
 *   <li>{@code PackageInstaller.createSession} abandons the session and throws
 *       {@link SecurityException} when the session targets a blocked package.</li>
 * </ul>
 *
 * <p>Everything is enforced with Xposed hooks only: no package state is changed, no system
 * partition is touched, and removing the module restores the original behavior completely.
 */
public class ModuleMain extends XposedModule {

    private static final String TAG = "HiViewBlock";

    private static final String CLS_PROCESS_LIST = "com.android.server.am.ProcessList";
    private static final String CLS_PROCESS_RECORD = "com.android.server.am.ProcessRecord";

    /** Packages that must never run and must never be updated / reinstalled. */
    private static final Set<String> BLOCKED = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.hihonor.hiview",
            "com.hihonor.hiviewpush",
            "com.hihonor.hiviewtunnel")));

    /** Installers that could bring the blocked packages back: system app updater / App Market / package installer. */
    private static final Set<String> INSTALLERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.hihonor.systemappsupdater",
            "com.hihonor.appmarket",
            "com.android.packageinstaller")));

    private static final int MAX_RETRY = 20;
    private static final long RETRY_DELAY_MS = 500L;

    private static volatile boolean sStartHooked;
    private static volatile boolean sRetryScheduled;
    private static volatile ClassLoader sServerLoader;
    private static int sRetries;

    private static volatile Field sProcessNameField;
    private static volatile boolean sProcessNameLookupFailed;

    /** Keep the system_server ClassLoader: only it can see ProcessList from services.jar. */
    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        sServerLoader = param.getClassLoader();
        ensureStartHook();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        if (param.isSystemServer()) {
            ensureStartHook();
            return;
        }
        String process = param.getProcessName();
        if (process != null && isBlockedProcess(process)) {
            kill("Blocked at process load: " + process);
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if (BLOCKED.contains(pkg)) {
            kill("Blocked at package load: " + pkg);
        } else if (INSTALLERS.contains(pkg)) {
            blockInstall(pkg, param);
        }
    }

    // ------------------------------------------------------------------
    // system_server: stop AMS from forking the blocked packages
    // ------------------------------------------------------------------

    private void ensureStartHook() {
        if (sStartHooked) {
            return;
        }
        Class<?> cls = null;
        ClassLoader serverLoader = sServerLoader;
        if (serverLoader != null) {
            try {
                cls = Class.forName(CLS_PROCESS_LIST, false, serverLoader);
            } catch (Throwable ignored) {
                // Fall back to the module ClassLoader (its parent is the system_server PathClassLoader).
            }
        }
        if (cls == null) {
            try {
                cls = Class.forName(CLS_PROCESS_LIST, false, ModuleMain.class.getClassLoader());
            } catch (Throwable t) {
                scheduleRetry();
                return;
            }
        }

        int count = 0;
        for (final Method m : cls.getDeclaredMethods()) {
            if (!"startProcessLocked".equals(m.getName())) {
                continue;
            }
            Class<?>[] types = m.getParameterTypes();
            if (types.length == 0) {
                continue;
            }
            // Entry: startProcessLocked(String processName, ApplicationInfo, ...) -> ProcessRecord
            final boolean entry = types[0] == String.class
                    && CLS_PROCESS_RECORD.equals(m.getReturnType().getName());
            // Record-based overloads: startProcessLocked(ProcessRecord, HostingRecord, ...)
            final boolean record = CLS_PROCESS_RECORD.equals(types[0].getName());
            if (!entry && !record) {
                continue;
            }
            final boolean returnsBoolean = m.getReturnType() == boolean.class;
            count++;
            hook(m).setId("hiviewblock-nostart-" + count).setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(new Hooker() {
                        @Override
                        public Object intercept(Chain chain) throws Throwable {
                            String processName;
                            if (entry) {
                                Object arg = chain.getArg(0);
                                processName = arg instanceof String ? (String) arg : null;
                            } else {
                                processName = processNameOf(chain.getArg(0));
                            }
                            if (processName != null && isBlockedProcess(processName)) {
                                info("Blocked process start (" + (entry ? "entry" : "restart path")
                                        + "): " + processName);
                                // Entry returns null so callers take their "failed to start" branch;
                                // boolean overloads report false; void overloads simply do not run.
                                return returnsBoolean ? Boolean.FALSE : null;
                            }
                            return chain.proceed();
                        }
                    });
        }
        if (count > 0) {
            sStartHooked = true;
            info("AMS process-start hooks installed: " + count + " (system_server)");
        } else {
            warn("No ProcessList.startProcessLocked overload found; AMS-level block is inactive");
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (sRetryScheduled || sStartHooked || sRetries >= MAX_RETRY) {
            return;
        }
        sRetryScheduled = true;
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    sRetryScheduled = false;
                    sRetries++;
                    ensureStartHook();
                    if (!sStartHooked && sRetries < MAX_RETRY) {
                        scheduleRetry();
                    }
                }
            }, RETRY_DELAY_MS);
        } catch (Throwable t) {
            sRetryScheduled = false;
        }
    }

    // ------------------------------------------------------------------
    // Installers: stop the blocked packages from being updated / reinstalled
    // ------------------------------------------------------------------

    private void blockInstall(final String installer, PackageLoadedParam param) {
        ClassLoader cl = param.getDefaultClassLoader();

        int archiveHooks = hookArchiveInfo("android.content.pm.PackageManager", cl, installer)
                + hookArchiveInfo("android.app.ApplicationPackageManager", cl, installer);
        if (archiveHooks == 0) {
            warn("getPackageArchiveInfo not found; APK-parse block is inactive: " + installer);
        } else {
            info("getPackageArchiveInfo hooks installed: " + archiveHooks + " (" + installer + ")");
        }

        try {
            Class<?> piClass = Class.forName("android.content.pm.PackageInstaller", false, cl);
            Class<?> paramsClass = Class.forName("android.content.pm.PackageInstaller$SessionParams",
                    false, cl);
            Method create = piClass.getDeclaredMethod("createSession", paramsClass);
            // PASSTHROUGH: this SecurityException must reach the installer so the install fails.
            hook(create).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object sessionId = chain.proceed();
                    if (!(sessionId instanceof Integer)) {
                        return sessionId;
                    }
                    int id = (Integer) sessionId;
                    PackageInstaller installerApi = (PackageInstaller) chain.getThisObject();
                    String target = blockedSessionPackage(installerApi, id);
                    if (target != null) {
                        info("Blocked update (install session): " + target + " <- " + installer);
                        try {
                            installerApi.abandonSession(id);
                        } catch (Throwable ignored) {
                            // The session may already be gone; the caller must still see a failure.
                        }
                        throw new SecurityException("HiViewBlock: blocked install of " + target);
                    }
                    return sessionId;
                }
            });
            info("PackageInstaller.createSession hook installed: " + installer);
        } catch (Throwable t) {
            error("Failed to hook PackageInstaller.createSession: " + installer, t);
        }
    }

    /** Hook every getPackageArchiveInfo overload on the given class; return the number of hooks. */
    private int hookArchiveInfo(String className, ClassLoader cl, final String installer) {
        int count = 0;
        try {
            Class<?> cls = Class.forName(className, false, cl);
            for (Method m : cls.getDeclaredMethods()) {
                if (!"getPackageArchiveInfo".equals(m.getName()) || Modifier.isAbstract(m.getModifiers())) {
                    continue;
                }
                hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        if (result instanceof PackageInfo) {
                            String p = ((PackageInfo) result).packageName;
                            if (p != null && BLOCKED.contains(p)) {
                                info("Blocked update (APK parse): " + p + " <- " + installer);
                                return null;
                            }
                        }
                        return result;
                    }
                });
                count++;
            }
        } catch (Throwable t) {
            error("Failed to hook " + className + ".getPackageArchiveInfo: " + installer, t);
        }
        return count;
    }

    /** Return the package name when the session targets a blocked package, otherwise null. */
    private static String blockedSessionPackage(PackageInstaller installerApi, int sessionId) {
        try {
            SessionInfo sessionInfo = installerApi.getSessionInfo(sessionId);
            if (sessionInfo == null) {
                return null;
            }
            String pkg = sessionInfo.getAppPackageName();
            return (pkg != null && BLOCKED.contains(pkg)) ? pkg : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Read ProcessRecord.processName (declared on the ProcessRecordInternal superclass). */
    private String processNameOf(Object record) {
        if (record == null) {
            return null;
        }
        try {
            Field field = sProcessNameField;
            if (field == null) {
                if (sProcessNameLookupFailed) {
                    return null;
                }
                Class<?> cls = record.getClass();
                while (cls != null) {
                    try {
                        field = cls.getDeclaredField("processName");
                        break;
                    } catch (NoSuchFieldException ignored) {
                        cls = cls.getSuperclass();
                    }
                }
                if (field == null) {
                    sProcessNameLookupFailed = true;
                    warn("ProcessRecord.processName field not found");
                    return null;
                }
                field.setAccessible(true);
                sProcessNameField = field;
            }
            Object value = field.get(record);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isBlockedProcess(String processName) {
        for (String pkg : BLOCKED) {
            if (processName.equals(pkg) || processName.startsWith(pkg + ":")) {
                return true;
            }
        }
        return false;
    }

    private void kill(String why) {
        info(why + ", pid=" + Process.myPid());
        Process.killProcess(Process.myPid());
    }

    private void info(String msg) {
        Log.i(TAG, msg);
        log(Log.INFO, TAG, msg);
    }

    private void warn(String msg) {
        Log.w(TAG, msg);
        log(Log.WARN, TAG, msg);
    }

    private void error(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        log(Log.ERROR, TAG, msg + ": " + t, t);
    }
}
