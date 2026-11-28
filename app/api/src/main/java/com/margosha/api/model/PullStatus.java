package com.margosha.api.model;

public record PullStatus(State state, long copied, long stored) {

    public enum State { IDLE, RUNNING, DONE }
}
