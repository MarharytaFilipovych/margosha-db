package com.margosha.api.model;

import java.util.List;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;

public record RecordRangesRequest(
        @NotEmpty(message = "ranges must not be empty")
        List<HashRange> ranges,

        @Min(value = 0, message = "after must be 0 or higher")
        long after,

        @Min(value = 1, message = "limit must be between 1 and 1000")
        @Max(value = 1000, message = "limit must be between 1 and 1000")
        int limit) {
}
