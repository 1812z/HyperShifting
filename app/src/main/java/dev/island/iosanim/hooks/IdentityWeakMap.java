package dev.island.iosanim.hooks;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Identity-keyed map with weakly held keys, so hook state never keeps SystemUI objects alive. */
final class IdentityWeakMap<V> {

    interface Consumer<V> {
        void accept(Object key, V value);
    }

    private static final class Entry<V> {
        final WeakReference<Object> key;
        V value;

        Entry(Object key, V value) {
            this.key = new WeakReference<>(key);
            this.value = value;
        }
    }

    private final List<Entry<V>> entries = new ArrayList<>();

    synchronized V get(Object key) {
        if (key == null) {
            return null;
        }
        for (Entry<V> entry : entries) {
            if (entry.key.get() == key) {
                return entry.value;
            }
        }
        return null;
    }

    synchronized void put(Object key, V value) {
        if (key == null) {
            return;
        }
        expunge();
        for (Entry<V> entry : entries) {
            if (entry.key.get() == key) {
                entry.value = value;
                return;
            }
        }
        entries.add(new Entry<>(key, value));
    }

    synchronized void remove(Object key) {
        Iterator<Entry<V>> iterator = entries.iterator();
        while (iterator.hasNext()) {
            Entry<V> entry = iterator.next();
            Object held = entry.key.get();
            if (held == null || held == key) {
                iterator.remove();
            }
        }
    }

    synchronized void forEach(Consumer<V> consumer) {
        for (Entry<V> entry : new ArrayList<>(entries)) {
            Object held = entry.key.get();
            if (held != null) {
                consumer.accept(held, entry.value);
            }
        }
        expunge();
    }

    synchronized void clear() {
        entries.clear();
    }

    private void expunge() {
        entries.removeIf(entry -> entry.key.get() == null);
    }
}
