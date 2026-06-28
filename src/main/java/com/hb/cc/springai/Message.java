package com.hb.cc.springai;

import java.util.Collections;
import java.util.Map;

/**
 * A single mailbox message.
 *
 * <p>Serialized as one JSON object per line in
 * {@code <mailboxDir>/<agent>.jsonl}. The {@link #ts} field is a
 * Unix epoch timestamp in seconds.
 *
 * <p>s16 adds a {@link #metadata} map carrying protocol-level fields
 * (e.g. {@code request_id}, {@code approve}) without altering the
 * core content/type/from/to fields.
 */
public record Message(
        String from,
        String to,
        String content,
        String type,
        double ts,
        Map<String, Object> metadata) {

    public static final String TYPE_MESSAGE = "message";
    public static final String TYPE_RESULT = "result";

    // ── s16 protocol message types ─────────────────────────────
    public static final String TYPE_SHUTDOWN_REQUEST = "shutdown_request";
    public static final String TYPE_SHUTDOWN_RESPONSE = "shutdown_response";
    public static final String TYPE_PLAN_REQUEST = "plan_approval_request";
    public static final String TYPE_PLAN_RESPONSE = "plan_approval_response";

    public Message {
        if (from == null) throw new IllegalArgumentException("from is required");
        if (to == null) throw new IllegalArgumentException("to is required");
        if (content == null) content = "";
        if (type == null) type = TYPE_MESSAGE;
        if (metadata == null) metadata = Collections.emptyMap();
    }
}
