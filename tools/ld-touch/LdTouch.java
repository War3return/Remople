import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * LD플레이어 안드로이드에 손가락 여러 개짜리 터치를 넣는다. 루트 없이 adb 셸 권한(INJECT_EVENTS)으로 동작한다.
 * PC 앱이 adb로 띄워 두고, 표준 입력으로 한 줄에 하나씩 보낸다:
 *
 *   손가락번호 x y 누름      (x, y는 지금 보이는 화면 기준 0~1, 누름은 1=닿음/움직임, 0=뗌)
 *   reset                    (닿아 있는 손가락을 모두 뗀다)
 *
 * 실행: adb shell CLASSPATH=/data/local/tmp/remople-ldtouch.dex app_process / LdTouch
 */
public class LdTouch {
    static final int MAX_FINGERS = 10;

    static final class Finger {
        int id;
        float x, y;
    }

    static final ArrayList<Finger> fingers = new ArrayList<>();
    static long downTime;
    static Object inputManager;
    static Method inject;
    static Object displayManager;
    static Method getDisplayInfo;

    public static void main(String[] args) throws Exception {
        // 안드로이드 14부터는 InputManagerGlobal, 그 전에는 InputManager
        Class<?> im;
        try {
            im = Class.forName("android.hardware.input.InputManagerGlobal");
        } catch (ClassNotFoundException e) {
            im = Class.forName("android.hardware.input.InputManager");
        }
        inputManager = im.getMethod("getInstance").invoke(null);
        inject = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);

        Class<?> dm = Class.forName("android.hardware.display.DisplayManagerGlobal");
        displayManager = dm.getMethod("getInstance").invoke(null);
        getDisplayInfo = dm.getMethod("getDisplayInfo", int.class);

        int[] size = displaySize();
        System.out.println("ready " + size[0] + " " + size[1]);
        System.out.flush();

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            try {
                handle(line.trim());
            } catch (Exception e) {
                System.out.println("error " + e);
                System.out.flush();
            }
        }
        releaseAll();   // PC 쪽이 끊기면 손가락이 눌린 채 남지 않게
    }

    /** 지금 방향 기준 화면 크기 (돌리면 가로·세로가 바뀐다). */
    static int[] displaySize() throws Exception {
        Object info = getDisplayInfo.invoke(displayManager, 0);
        Class<?> c = info.getClass();
        return new int[] { c.getField("logicalWidth").getInt(info), c.getField("logicalHeight").getInt(info) };
    }

    static void handle(String line) throws Exception {
        if (line.startsWith("﻿")) line = line.substring(1);   // 보내는 쪽이 맨 앞에 붙였을 수 있는 BOM
        if (line.isEmpty()) return;
        if (line.equals("reset")) {
            releaseAll();
            return;
        }
        String[] p = line.split(" ");
        if (p.length < 4) return;
        int id = Integer.parseInt(p[0]);
        float u = Math.max(0f, Math.min(1f, Float.parseFloat(p[1])));
        float v = Math.max(0f, Math.min(1f, Float.parseFloat(p[2])));
        boolean down = !p[3].equals("0");

        int index = indexOf(id);
        if (!down) {
            if (index >= 0) lift(index);
            return;
        }
        int[] size = displaySize();
        float x = u * (size[0] - 1), y = v * (size[1] - 1);
        long now = SystemClock.uptimeMillis();
        if (index >= 0) {
            Finger f = fingers.get(index);
            f.x = x;
            f.y = y;
            send(MotionEvent.ACTION_MOVE, now);
            return;
        }
        if (fingers.size() >= MAX_FINGERS) return;
        Finger f = new Finger();
        f.id = id;
        f.x = x;
        f.y = y;
        fingers.add(f);
        if (fingers.size() == 1) {
            downTime = now;
            send(MotionEvent.ACTION_DOWN, now);
        } else {
            send(MotionEvent.ACTION_POINTER_DOWN | ((fingers.size() - 1) << MotionEvent.ACTION_POINTER_INDEX_SHIFT), now);
        }
    }

    static int indexOf(int id) {
        for (int i = 0; i < fingers.size(); i++) if (fingers.get(i).id == id) return i;
        return -1;
    }

    static void lift(int index) throws Exception {
        long now = SystemClock.uptimeMillis();
        if (fingers.size() == 1) send(MotionEvent.ACTION_UP, now);
        else send(MotionEvent.ACTION_POINTER_UP | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT), now);
        fingers.remove(index);
    }

    static void releaseAll() throws Exception {
        while (!fingers.isEmpty()) lift(fingers.size() - 1);
    }

    static void send(int action, long now) throws Exception {
        int n = fingers.size();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            Finger f = fingers.get(i);
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = f.id;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = f.x;
            coords[i].y = f.y;
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, n, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        inject.invoke(inputManager, ev, 0);   // 0 = 기다리지 않고 넣기
        ev.recycle();
    }
}
