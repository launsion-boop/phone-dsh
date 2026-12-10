// SPDX-License-Identifier: MIT
// Persistent Android TV input-injection daemon launched once over ADB:
//   stty -echo 2>/dev/null; CLASSPATH=/data/local/tmp/pdsh-input-daemon-v1.dex exec app_process / PdshInputDaemon
//
// Inspired by StudyOnTV's AdbInputDaemon (commit f62def2):
// Avoids spawning a fresh ART VM per `/system/bin/input` call (350-900ms on TV boxes),
// cutting D-Pad / tap / swipe injection latency to ~2-15ms.
//
// Line protocol (UTF-8, LF-delimited):
//   Startup: prints "@READY" on stdout (or "@FAIL <reason>") and flushes.
//   Requests:
//     k <seq> <keyCode>
//     t <seq> <x> <y>
//     s <seq> <x1> <y1> <x2> <y2> <durationMs>
//     p <seq>
//     q
//   Responses:
//     @<seq> OK
//     @<seq> ERR <detail>

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

public final class PdshInputDaemon {
    private static final int MODE_ASYNC = 0;

    private static final class Injector {
        final Object target;
        final Method method;

        Injector(Object target, Method method) {
            this.target = target;
            this.method = method;
        }

        void inject(InputEvent event) throws Exception {
            method.invoke(target, event, MODE_ASYNC);
        }
    }

    private static Injector resolveInjector() throws Exception {
        try {
            Looper.prepare();
        } catch (Throwable ignored) {
        }

        Throwable lastError = null;

        // 1. Android 14+ (API 34+): InputManagerGlobal.getInstance().injectInputEvent(InputEvent, int)
        try {
            Class<?> cls = Class.forName("android.hardware.input.InputManagerGlobal");
            Object inst = cls.getMethod("getInstance").invoke(null);
            if (inst != null) {
                Method m = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                return new Injector(inst, m);
            }
        } catch (Throwable t) {
            lastError = t;
        }

        // 2. Android 5-13 (API 21-33): InputManager.getInstance().injectInputEvent(InputEvent, int)
        try {
            Class<?> cls = Class.forName("android.hardware.input.InputManager");
            Object inst = cls.getMethod("getInstance").invoke(null);
            if (inst != null) {
                Method m = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                return new Injector(inst, m);
            }
        } catch (Throwable t) {
            lastError = t;
        }

        // 3. Universal Binder fallback: ServiceManager.getService("input") -> IInputManager$Stub
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class).invoke(null, "input");
            if (binder != null) {
                Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
                Class<?> ibinderCls = Class.forName("android.os.IBinder");
                Object iface = stub.getMethod("asInterface", ibinderCls).invoke(null, binder);
                if (iface != null) {
                    Method m = iface.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                    return new Injector(iface, m);
                }
            }
        } catch (Throwable t) {
            lastError = t;
        }

        throw new IllegalStateException("Unable to resolve InputManager injector", lastError);
    }

    private static void injectKey(Injector injector, int keyCode) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        KeyEvent up = new KeyEvent(
                now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        injector.inject(down);
        injector.inject(up);
    }

    private static void injectMotion(
            Injector injector, long downTime, long eventTime, int action, float x, float y
    ) throws Exception {
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        try {
            ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            injector.inject(ev);
        } finally {
            ev.recycle();
        }
    }

    private static void injectTap(Injector injector, float x, float y) throws Exception {
        long now = SystemClock.uptimeMillis();
        injectMotion(injector, now, now, MotionEvent.ACTION_DOWN, x, y);
        injectMotion(injector, now, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y);
    }

    private static void injectSwipe(
            Injector injector, float x1, float y1, float x2, float y2, int durationMs
    ) throws Exception {
        int dur = Math.max(40, Math.min(durationMs, 2000));
        int steps = Math.max(3, Math.min(dur / 16, 60));
        long start = SystemClock.uptimeMillis();
        injectMotion(injector, start, start, MotionEvent.ACTION_DOWN, x1, y1);
        for (int i = 1; i < steps; i++) {
            long target = start + ((long) dur * i) / steps;
            long sleepMs = target - SystemClock.uptimeMillis();
            if (sleepMs > 0) {
                Thread.sleep(sleepMs);
            }
            float ratio = (float) i / (float) steps;
            float cx = x1 + (x2 - x1) * ratio;
            float cy = y1 + (y2 - y1) * ratio;
            injectMotion(injector, start, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy);
        }
        long rem = (start + dur) - SystemClock.uptimeMillis();
        if (rem > 0) {
            Thread.sleep(rem);
        }
        injectMotion(injector, start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2);
    }

    private static String safeError(Throwable t) {
        Throwable cause = t.getCause() != null ? t.getCause() : t;
        String msg = cause.getMessage();
        if (msg == null) msg = "";
        return cause.getClass().getSimpleName() + ":" + msg.replace('\n', ' ').replace('\r', ' ');
    }

    public static void main(String[] args) {
        final Injector injector;
        try {
            injector = resolveInjector();
        } catch (Throwable t) {
            System.out.println("@FAIL " + safeError(t));
            System.out.flush();
            return;
        }

        System.out.println("@READY");
        System.out.flush();

        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8)
            );
            String rawLine;
            while ((rawLine = reader.readLine()) != null) {
                String line = rawLine.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+");
                if (parts.length == 0) continue;

                String op = parts[0];
                if ("q".equals(op)) {
                    break;
                }
                if (parts.length < 2) continue;

                final long seq;
                try {
                    seq = Long.parseLong(parts[1]);
                } catch (NumberFormatException ignored) {
                    continue;
                }

                try {
                    if ("p".equals(op)) {
                        // ping no-op
                    } else if ("k".equals(op) && parts.length >= 3) {
                        int keyCode = Integer.parseInt(parts[2]);
                        injectKey(injector, keyCode);
                    } else if ("t".equals(op) && parts.length >= 4) {
                        float x = Float.parseFloat(parts[2]);
                        float y = Float.parseFloat(parts[3]);
                        injectTap(injector, x, y);
                    } else if ("s".equals(op) && parts.length >= 7) {
                        float x1 = Float.parseFloat(parts[2]);
                        float y1 = Float.parseFloat(parts[3]);
                        float x2 = Float.parseFloat(parts[4]);
                        float y2 = Float.parseFloat(parts[5]);
                        int dur = Integer.parseInt(parts[6]);
                        injectSwipe(injector, x1, y1, x2, y2, dur);
                    } else {
                        System.out.println("@" + seq + " ERR bad_args");
                        System.out.flush();
                        continue;
                    }
                    System.out.println("@" + seq + " OK");
                } catch (Throwable t) {
                    System.out.println("@" + seq + " ERR " + safeError(t));
                }
                System.out.flush();
            }
        } catch (Throwable ignored) {
        }
    }
}
