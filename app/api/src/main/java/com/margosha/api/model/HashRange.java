package com.margosha.api.model;

/**
 * Hashes on the ring from {@code start} (included) to {@code end} (not included). When {@code start} is not below
 * {@code end}, the range goes past the largest hash and continues from the smallest one, so {@code start == end} is the whole ring.
 */
public record HashRange(long start, long end) {

    public boolean contains(long hash) {
        if (start < end) {
            return hash >= start && hash < end;
        }
        return hash >= start || hash < end;
    }
}
