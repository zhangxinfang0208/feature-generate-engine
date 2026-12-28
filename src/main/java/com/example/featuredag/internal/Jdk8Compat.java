package com.example.featuredag.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Pure Java 8 compatibility helpers preserving Java 9-21 standard library semantics
 * (immutability, null-rejection, blank detection, and exception contracts).
 */
public final class Jdk8Compat {

    private Jdk8Compat() {}

    public static boolean isBlank(String value) {
        Objects.requireNonNull(value, "value");
        int length = value.length();
        for (int i = 0; i < length; ) {
            int cp = value.codePointAt(i);
            if (!Character.isWhitespace(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    public static String strip(String value) {
        Objects.requireNonNull(value, "value");
        int length = value.length();
        int start = 0;
        while (start < length) {
            int cp = value.codePointAt(start);
            if (!Character.isWhitespace(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        int end = length;
        while (end > start) {
            int cp = value.codePointBefore(end);
            if (!Character.isWhitespace(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return (start == 0 && end == length) ? value : value.substring(start, end);
    }

    public static <T> List<T> listOf() {
        return Collections.emptyList();
    }

    public static <T> List<T> listOf(T e1) {
        return Collections.singletonList(Objects.requireNonNull(e1));
    }

    public static <T> List<T> listOf(T e1, T e2) {
        List<T> list = new ArrayList<T>(2);
        list.add(Objects.requireNonNull(e1));
        list.add(Objects.requireNonNull(e2));
        return Collections.unmodifiableList(list);
    }

    public static <T> List<T> listOf(T e1, T e2, T e3) {
        List<T> list = new ArrayList<T>(3);
        list.add(Objects.requireNonNull(e1));
        list.add(Objects.requireNonNull(e2));
        list.add(Objects.requireNonNull(e3));
        return Collections.unmodifiableList(list);
    }

    public static <T> List<T> listOf(T e1, T e2, T e3, T e4) {
        List<T> list = new ArrayList<T>(4);
        list.add(Objects.requireNonNull(e1));
        list.add(Objects.requireNonNull(e2));
        list.add(Objects.requireNonNull(e3));
        list.add(Objects.requireNonNull(e4));
        return Collections.unmodifiableList(list);
    }

    public static <T> List<T> listOf(T e1, T e2, T e3, T e4, T e5) {
        List<T> list = new ArrayList<T>(5);
        list.add(Objects.requireNonNull(e1));
        list.add(Objects.requireNonNull(e2));
        list.add(Objects.requireNonNull(e3));
        list.add(Objects.requireNonNull(e4));
        list.add(Objects.requireNonNull(e5));
        return Collections.unmodifiableList(list);
    }

    @SafeVarargs
    public static <T> List<T> listOf(T... elements) {
        Objects.requireNonNull(elements);
        if (elements.length == 0) {
            return Collections.emptyList();
        }
        List<T> list = new ArrayList<T>(elements.length);
        for (T element : elements) {
            list.add(Objects.requireNonNull(element));
        }
        return Collections.unmodifiableList(list);
    }

    public static <T> List<T> copyOfList(Collection<? extends T> source) {
        Objects.requireNonNull(source);
        if (source.isEmpty()) {
            return Collections.emptyList();
        }
        List<T> list = new ArrayList<T>(source.size());
        for (T element : source) {
            list.add(Objects.requireNonNull(element));
        }
        return Collections.unmodifiableList(list);
    }

    public static <T> Set<T> setOf() {
        return Collections.emptySet();
    }

    public static <T> Set<T> setOf(T e1) {
        return Collections.singleton(Objects.requireNonNull(e1));
    }

    public static <T> Set<T> setOf(T e1, T e2) {
        Objects.requireNonNull(e1);
        Objects.requireNonNull(e2);
        if (e1.equals(e2)) {
            throw new IllegalArgumentException("duplicate element: " + e2);
        }
        Set<T> set = new LinkedHashSet<T>(4);
        set.add(e1);
        set.add(e2);
        return Collections.unmodifiableSet(set);
    }

    public static <T> Set<T> setOf(T e1, T e2, T e3) {
        Set<T> set = new LinkedHashSet<T>(4);
        addUnique(set, e1);
        addUnique(set, e2);
        addUnique(set, e3);
        return Collections.unmodifiableSet(set);
    }

    @SafeVarargs
    public static <T> Set<T> setOf(T... elements) {
        Objects.requireNonNull(elements);
        if (elements.length == 0) {
            return Collections.emptySet();
        }
        Set<T> set = new LinkedHashSet<T>((int) Math.ceil(elements.length / 0.75d));
        for (T element : elements) {
            addUnique(set, element);
        }
        return Collections.unmodifiableSet(set);
    }

    private static <T> void addUnique(Set<T> set, T element) {
        Objects.requireNonNull(element);
        if (!set.add(element)) {
            throw new IllegalArgumentException("duplicate element: " + element);
        }
    }

    public static <T> Set<T> copyOfSet(Collection<? extends T> source) {
        Objects.requireNonNull(source);
        if (source.isEmpty()) {
            return Collections.emptySet();
        }
        Set<T> set = new LinkedHashSet<T>((int) Math.ceil(source.size() / 0.75d));
        for (T element : source) {
            set.add(Objects.requireNonNull(element));
        }
        return Collections.unmodifiableSet(set);
    }

    public static <K, V> Map<K, V> mapOf() {
        return Collections.emptyMap();
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1) {
        return Collections.singletonMap(Objects.requireNonNull(k1), Objects.requireNonNull(v1));
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2) {
        Map<K, V> map = newLinkedHashMap(2);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2, K k3, V v3) {
        Map<K, V> map = newLinkedHashMap(3);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4) {
        Map<K, V> map = newLinkedHashMap(4);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5) {
        Map<K, V> map = newLinkedHashMap(5);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5, K k6, V v6) {
        Map<K, V> map = newLinkedHashMap(6);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        putUnique(map, k6, v6);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5,
            K k6, V v6, K k7, V v7) {
        Map<K, V> map = newLinkedHashMap(7);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        putUnique(map, k6, v6);
        putUnique(map, k7, v7);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5,
            K k6, V v6, K k7, V v7, K k8, V v8) {
        Map<K, V> map = newLinkedHashMap(8);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        putUnique(map, k6, v6);
        putUnique(map, k7, v7);
        putUnique(map, k8, v8);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5,
            K k6, V v6, K k7, V v7, K k8, V v8, K k9, V v9) {
        Map<K, V> map = newLinkedHashMap(9);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        putUnique(map, k6, v6);
        putUnique(map, k7, v7);
        putUnique(map, k8, v8);
        putUnique(map, k9, v9);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> mapOf(
            K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5,
            K k6, V v6, K k7, V v7, K k8, V v8, K k9, V v9, K k10, V v10) {
        Map<K, V> map = newLinkedHashMap(10);
        putUnique(map, k1, v1);
        putUnique(map, k2, v2);
        putUnique(map, k3, v3);
        putUnique(map, k4, v4);
        putUnique(map, k5, v5);
        putUnique(map, k6, v6);
        putUnique(map, k7, v7);
        putUnique(map, k8, v8);
        putUnique(map, k9, v9);
        putUnique(map, k10, v10);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map.Entry<K, V> entry(K key, V value) {
        return new AbstractMap.SimpleImmutableEntry<K, V>(
                Objects.requireNonNull(key), Objects.requireNonNull(value));
    }

    @SafeVarargs
    public static <K, V> Map<K, V> mapOfEntries(Map.Entry<? extends K, ? extends V>... entries) {
        Objects.requireNonNull(entries);
        if (entries.length == 0) {
            return Collections.emptyMap();
        }
        Map<K, V> map = newLinkedHashMap(entries.length);
        for (Map.Entry<? extends K, ? extends V> entry : entries) {
            Objects.requireNonNull(entry);
            putUnique(map, entry.getKey(), entry.getValue());
        }
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> copyOfMap(Map<? extends K, ? extends V> source) {
        Objects.requireNonNull(source);
        if (source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<K, V> map = newLinkedHashMap(source.size());
        for (Map.Entry<? extends K, ? extends V> entry : source.entrySet()) {
            map.put(Objects.requireNonNull(entry.getKey()), Objects.requireNonNull(entry.getValue()));
        }
        return Collections.unmodifiableMap(map);
    }

    private static <K, V> void putUnique(Map<K, V> map, K key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        if (map.containsKey(key)) {
            throw new IllegalArgumentException("duplicate key: " + key);
        }
        map.put(key, value);
    }

    public static <K, V> LinkedHashMap<K, V> newLinkedHashMap(int numMappings) {
        if (numMappings < 0) {
            throw new IllegalArgumentException("Negative number of mappings: " + numMappings);
        }
        return new LinkedHashMap<K, V>((int) Math.ceil(numMappings / 0.75d));
    }

    /** Matches Java 16 Stream.toList(): unmodifiable list preserving encounter order and allowing nulls. */
    public static <T> List<T> toList(Stream<? extends T> stream) {
        Objects.requireNonNull(stream, "stream");
        List<T> list = new ArrayList<T>();
        for (Iterator<? extends T> iterator = stream.iterator(); iterator.hasNext(); ) {
            list.add(iterator.next());
        }
        return list.isEmpty() ? Collections.<T>emptyList() : Collections.unmodifiableList(list);
    }

    public static <T> T first(List<T> list) {
        if (list.isEmpty()) {
            throw new NoSuchElementException();
        }
        return list.get(0);
    }

    public static <T> T last(List<T> list) {
        int size = list.size();
        if (size == 0) {
            throw new NoSuchElementException();
        }
        return list.get(size - 1);
    }

    public static int checkIndex(int index, int length) {
        if (index < 0 || index >= length) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + length);
        }
        return index;
    }

    public static IndexOutOfBoundsException indexOutOfBounds(int index) {
        return new IndexOutOfBoundsException("Index out of range: " + index);
    }

    public static String readString(Path path, Charset charset) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(charset, "charset");
        byte[] bytes = Files.readAllBytes(path);
        return charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    public static Path writeString(Path path, CharSequence content, Charset charset) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(charset, "charset");
        ByteBuffer encoded = charset.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(content));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return Files.write(path, bytes);
    }

    public static byte[] readAllBytes(InputStream input) throws IOException {
        Objects.requireNonNull(input, "input");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }
}
