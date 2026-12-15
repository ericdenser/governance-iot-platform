package com.eric.agentmqtt.service;

// XADD failed: the message must not be acked to the broker, so it comes back on reconnect
public class StreamPublishException extends RuntimeException {
    public StreamPublishException(String stream, Throwable cause) {
        super("XADD " + stream + " failed: " + cause.getMessage(), cause);
    }
}
