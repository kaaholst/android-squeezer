package uk.org.ngo.squeezer.service;

//import android.util.Log;
//import java.text.MessageFormat;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class StreamProcessor {
//    private static final String TAG = StreamProcessor.class.getSimpleName();

    interface Listener {
        void onArray(StreamProcessor processor, String json);

        void onFailure(StreamProcessor processor, Throwable failure, String reason);
    }

    private final Listener listener;
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
    private final ByteBuffer pendingBytes = ByteBuffer.allocate(4);
    private final CharBuffer decoded = CharBuffer.allocate(4192);
    private final StringBuilder currentArray = new StringBuilder();
    private volatile boolean active = true;
    private boolean inString;
    private boolean escaped;
    private int depth;

    StreamProcessor(Listener listener) {
        this.listener = listener;
        pendingBytes.flip();
    }

    boolean isActive() {
        return active;
    }

    void deactivate() {
        active = false;
    }

    void accept(ByteBuffer content) {
        List<String> arrays = new ArrayList<>();
        Throwable failure = null;
        String failureReason = null;
        synchronized (this) {
            if (!active) return;

            ByteBuffer input;
            if (pendingBytes.hasRemaining()) {
                input = ByteBuffer.allocate(pendingBytes.remaining() + content.remaining());
                input.put(pendingBytes);
                input.put(content);
                input.flip();
            } else {
                input = content;
            }

            CoderResult result;
            do {
                result = decoder.decode(input, decoded, false);
                decoded.flip();
                Failure dataFailure = onData(decoded.toString(), arrays);
                decoded.clear();
                if (dataFailure != null) {
                    active = false;
                    failure = dataFailure.failure;
                    failureReason = dataFailure.reason;
                    break;
                }
                if (result.isError()) {
                    active = false;
                    failure = new IllegalArgumentException(result.toString());
                    failureReason = "Error decoding LMS stream to UTF8";
                    break;
                } else if (result.isUnderflow()) {
                    pendingBytes.clear();
                    pendingBytes.put(input);
                    pendingBytes.flip();
                }
            } while (result.isOverflow());
        }

        for (String json : arrays) {
            listener.onArray(this, json);
        }
        if (failure != null) listener.onFailure(this, failure, failureReason);
    }

    private Failure onData(String chunk, List<String> arrays) {
//        if (chunk.length() > 68)
//            Log.v(TAG, MessageFormat.format("onData: {0} ... {1}", chunk.substring(0, 32), chunk.substring(chunk.length() - 32)));
//        else
//            Log.v(TAG, MessageFormat.format("onData: {0}", chunk));
        for (int i = 0; i < chunk.length() && active; i++) {
            char c = chunk.charAt(i);
            if (depth == 0) {
                if (Character.isWhitespace(c)) continue;
                if (c != '[') return new Failure(new IllegalArgumentException(chunk), "Expected a top-level JSON array");
                currentArray.setLength(0);
                currentArray.append(c);
                depth = 1;
                continue;
            }

            currentArray.append(c);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }

            if (c == '"') inString = true;
            else if (c == '[') depth++;
            else if (c == ']' && --depth == 0) {
                arrays.add(currentArray.toString());
                currentArray.setLength(0);
            }
        }
        return null;
    }

    private record Failure(Throwable failure, String reason) {
    }
}
