package com.wb.extrotator;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 内屏「分辨率与 DPI」的预设存取。
 *
 * <p>跟封面屏那套 {@link CoverPresets} 分开存：那一套是 Beta 里改外屏尺寸用的，
 * 这一套跟着「内屏分辨率接管」走，两边的档位没有任何关系，混在一个文件里删的时候容易误伤。
 *
 * <p>存成 JSON 数组而不是拆成一堆下标 key：预设条数会变，删中间一条时下标 key
 * 特别容易漏删（CoverPresets 里踩过同样的坑，这里沿用它的写法）。
 */
public final class ResPresets {

    private static final String FILE = "extrot_res_presets";
    private static final String KEY_LIST = "list";
    /** 最多留几条：再多下拉列表就长到不好点了 */
    public static final int MAX = 12;

    private ResPresets() {
    }

    /** 一组预设：名称 + 分辨率 + DPI（dpi=0 表示不改密度） */
    public static final class Preset {
        public String name;
        public int w;
        public int h;
        public int dpi;

        public Preset(String name, int w, int h, int dpi) {
            this.name = name;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
        }

        /** 下拉里显示的一行字，例如 "1080p · 1080×1920" */
        public String label() {
            return name + " · " + w + "×" + h;
        }
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /**
     * 读全部预设。
     *
     * <p>只有「从没存过」才给出厂四条；用户把预设全删光后读回来就是空列表 ——
     * 删掉的东西不该在下次启动时自己冒回来。
     *
     * @param physW/physH/physDpi 内屏面板原生值，用来生成「原生」那一档；传 0 用 Z Flip5 已知值兜底
     */
    public static List<Preset> load(Context c, int physW, int physH, int physDpi) {
        List<Preset> out = new ArrayList<>();
        String raw = sp(c).getString(KEY_LIST, null);
        if (raw == null) {
            return defaults(physW, physH, physDpi);
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Preset(o.optString("name", "预设 " + (i + 1)),
                        o.optInt("w"), o.optInt("h"), o.optInt("dpi")));
            }
        } catch (Throwable t) {
            return defaults(physW, physH, physDpi);
        }
        return out;
    }

    public static void save(Context c, List<Preset> list) {
        JSONArray arr = new JSONArray();
        for (Preset p : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("name", p.name);
                o.put("w", p.w);
                o.put("h", p.h);
                o.put("dpi", p.dpi);
            } catch (Throwable ignored) {
            }
            arr.put(o);
        }
        sp(c).edit().putString(KEY_LIST, arr.toString()).apply();
    }

    public static void removeAt(Context c, List<Preset> list, int index) {
        if (index < 0 || index >= list.size()) {
            return;
        }
        list.remove(index);
        save(c, list);
    }

    /**
     * 出厂四条：原生、1080p、2k、4k。
     *
     * <p>DPI 跟着宽度等比缩，这样「一屏能放多少内容」不变，变的只是渲染分辨率 ——
     * 这正是改内屏分辨率最常见的两种用法：压低负载（1080p）或投到高分辨率便携屏时更清晰（2k / 4k）。
     */
    private static List<Preset> defaults(int physW, int physH, int physDpi) {
        if (physW <= 0 || physH <= 0) {
            physW = 1080;
            physH = 2640;
        }
        if (physDpi <= 0) {
            physDpi = 480;
        }
        List<Preset> out = new ArrayList<>();
        out.add(new Preset("原生", physW, physH, physDpi));
        int[][] tiers = {{1080, 1920}, {1440, 2560}, {2160, 3840}};
        String[] names = {"1080p", "2k", "4k"};
        for (int i = 0; i < tiers.length; i++) {
            int w = tiers[i][0];
            int h = tiers[i][1];
            int dpi = Math.round(physDpi * (float) w / physW);
            out.add(new Preset(names[i], w, h, dpi));
        }
        return out;
    }
}
