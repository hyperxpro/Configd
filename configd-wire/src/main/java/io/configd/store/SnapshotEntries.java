package io.configd.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The entries of a config snapshot in the one canonical order every snapshot encoder writes:
 * ascending by the key's UTF-8 bytes, compared unsigned. {@link HamtMap#forEach} order is not canonical:
 * keys whose {@code hashCode()} collide (e.g. {@code "Aa"} and {@code "BB"}) iterate in insertion order,
 * so two nodes holding the same logical state could otherwise serialize, and hash, different bytes.
 * Readers never depend on the order; keys are unique, so the sort is total.
 *
 * @param keys   UTF-8 key bytes, canonical order
 * @param values the value bytes, parallel to {@code keys} (zero-copy; callers MUST NOT mutate)
 */
public record SnapshotEntries(List<byte[]> keys, List<byte[]> values) {

    public static SnapshotEntries canonical(HamtMap<String, VersionedValue> data) {
        List<byte[][]> pairs = new ArrayList<>(data.size());
        data.forEach((key, vv) -> pairs.add(new byte[][]{key.getBytes(StandardCharsets.UTF_8), vv.valueUnsafe()}));
        pairs.sort((a, b) -> Arrays.compareUnsigned(a[0], b[0]));
        List<byte[]> keys = new ArrayList<>(pairs.size());
        List<byte[]> values = new ArrayList<>(pairs.size());
        for (byte[][] p : pairs) {
            keys.add(p[0]);
            values.add(p[1]);
        }
        return new SnapshotEntries(keys, values);
    }

    public int size() {
        return keys.size();
    }
}
