package com.modelpatchbay.business.gateway.stream;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;

public class GatewayStream implements Iterator<GatewayStreamEvent>, Closeable {

    private final BufferedReader reader;
    private final InputStream input;
    private final ObjectMapper objectMapper;
    private GatewayStreamEvent pending;
    private boolean finished;

    public GatewayStream(InputStream input, ObjectMapper objectMapper) {
        this.input = input;
        this.reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean hasNext() {
        if (pending != null) {
            return true;
        }
        if (finished) {
            return false;
        }
        pending = readEvent();
        if (pending == null) {
            finished = true;
            return false;
        }
        return true;
    }

    @Override
    public GatewayStreamEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        GatewayStreamEvent event = pending;
        pending = null;
        return event;
    }

    @Override
    public void close() {
        finished = true;
        // Close the underlying stream first: closing the BufferedReader while a
        // reader thread is blocked in readLine() can wait on its lock and never
        // unblock the read.
        try {
            input.close();
        } catch (IOException ignored) {
            // closing a broken upstream is best effort
        }
        try {
            reader.close();
        } catch (IOException ignored) {
            // closing a broken upstream is best effort
        }
    }

    private GatewayStreamEvent readEvent() {
        String eventName = null;
        StringBuilder data = null;
        try {
            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    return data == null ? null : parse(eventName, data.toString());
                }
                if (line.isEmpty()) {
                    if (data != null && !data.isEmpty()) {
                        return parse(eventName, data.toString());
                    }
                    eventName = null;
                    data = null;
                    continue;
                }
                if (line.startsWith(":")) {
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (data == null) {
                        data = new StringBuilder();
                    } else {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                }
            }
        } catch (IOException exception) {
            throw new GatewayStreamException("cannot read upstream stream", exception);
        }
    }

    @SuppressWarnings("unchecked")
    private GatewayStreamEvent parse(String eventName, String data) {
        if ("[DONE]".equals(data)) {
            GatewayStreamEvent done = new GatewayStreamEvent();
            done.setKind(GatewayStreamEvent.Kind.DONE);
            done.setIncomplete(false);
            return done;
        }
        Map<String, Object> payload;
        try {
            payload = objectMapper.readValue(data, Map.class);
        } catch (JacksonException exception) {
            throw new GatewayStreamException("invalid upstream SSE JSON", exception);
        }

        var event = GatewayStreamEvent.Kind.fromWire(eventName);
        GatewayStreamEvent result = new GatewayStreamEvent();
        if (event == GatewayStreamEvent.Kind.ERROR) {
            result.setKind(GatewayStreamEvent.Kind.ERROR);
            result.setCode(asString(payload.get("code")));
            result.setMessage(asString(payload.get("message")));
            return result;
        }
        if (event == GatewayStreamEvent.Kind.DONE) {
            result.setKind(GatewayStreamEvent.Kind.DONE);
            result.setIncomplete(Boolean.TRUE.equals(payload.get("incomplete")));
            result.setFinishReason(asString(payload.get("finish_reason")));
            result.setRequestId(asString(payload.get("request_id")));
            return result;
        }
        result.setKind(GatewayStreamEvent.Kind.DELTA);
        result.setContent(asString(payload.get("content")));
        result.setRequestId(asString(payload.get("request_id")));
        return result;
    }

    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
