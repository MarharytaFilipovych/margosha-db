package com.margosha.api.model;

public record PullStatus(State state, long copied, long stored, long left) {

    public enum State { IDLE, RUNNING, DONE }
}
