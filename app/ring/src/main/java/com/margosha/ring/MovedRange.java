package com.margosha.ring;

public record MovedRange(long start, long end, String fromShard, String toShard) {

    public boolean contains(long hash) {
        if (start < end) {
            return hash >= start && hash < end;
        }
        return hash >= start || hash < end;
    }
}
