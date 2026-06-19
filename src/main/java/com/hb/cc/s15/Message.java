package com.hb.cc.s15;

/**
 * A single mailbox message.
 *
 * <p>Serialized as one JSON object per line in
 * {@code <mailboxDir>/<agent>.jsonl}. The {@link #ts} field is a
 * Unix epoch timestamp in seconds (matching the Python teaching
 * example's {@code time.time()}).
 */
public record Message(
        String from,
        String to,
        String content,
        String type,
        double ts) {

    public static final String TYPE_MESSAGE = "message";
    public static final String TYPE_RESULT = "result";

    public Message {
        if (from == null) throw new IllegalArgumentException("from is required");
        if (to == null) throw new IllegalArgumentException("to is required");
        if (content == null) throw new IllegalArgumentException("content is required");
        if (type == null) type = TYPE_MESSAGE;
    }
}
