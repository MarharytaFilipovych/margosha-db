package com.margosha.api.model;

import java.util.List;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

public record PullRequest(
        @NotBlank(message = "sourceUrl must be set")
        String sourceUrl,

        @NotEmpty(message = "ranges must not be empty")
        List<HashRange> ranges) {
}
