package cn.zenoxs.yuisync.core.ui;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * 显存纹理 LRU：超过容量时淘汰最久未用的纹理并通过 {@code releaser} 立即释放；{@link #clear()} 释放全部。
 * 只在渲染线程使用（非线程安全）。
 *
 * @param <H> 纹理句柄类型（Mod 侧为已注册的 Identifier）
 */
public final class TextureLru<H> {
    private final int capacity;
    private final BiConsumer<String, H> releaser;
    private final LinkedHashMap<String, H> map = new LinkedHashMap<>(16, 0.75f, true);

    public TextureLru(int capacity, BiConsumer<String, H> releaser) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity 必须为正数");
        this.capacity = capacity;
        this.releaser = releaser;
    }

    public int capacity() {
        return capacity;
    }

    public int size() {
        return map.size();
    }

    public boolean contains(String key) {
        return map.containsKey(key);
    }

    /** 命中时刷新为最近使用。 */
    public H get(String key) {
        return map.get(key);
    }

    /** 放入（同键旧句柄先释放），超出容量时淘汰最久未用。 */
    public void put(String key, H handle) {
        H old = map.put(key, handle);
        if (old != null && old != handle) releaser.accept(key, old);
        if (map.size() <= capacity) return;
        List<Map.Entry<String, H>> evicted = new ArrayList<>();
        Iterator<Map.Entry<String, H>> it = map.entrySet().iterator();
        while (map.size() - evicted.size() > capacity && it.hasNext()) {
            Map.Entry<String, H> e = it.next();
            if (e.getKey().equals(key)) continue;
            evicted.add(Map.entry(e.getKey(), e.getValue()));
        }
        for (Map.Entry<String, H> e : evicted) {
            map.remove(e.getKey());
            releaser.accept(e.getKey(), e.getValue());
        }
    }

    public void remove(String key) {
        H h = map.remove(key);
        if (h != null) releaser.accept(key, h);
    }

    /** 释放全部纹理（关闭 / 切换资源时）。 */
    public void clear() {
        List<Map.Entry<String, H>> all = new ArrayList<>(map.entrySet());
        map.clear();
        for (Map.Entry<String, H> e : all) releaser.accept(e.getKey(), e.getValue());
    }
}
