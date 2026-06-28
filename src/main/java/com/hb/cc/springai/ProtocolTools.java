package com.hb.cc.springai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Three Lead-side protocol tools: request_shutdown,
 * request_plan, review_plan.
 */
public final class ProtocolTools {

    public static final String REQUEST_SHUTDOWN = "request_shutdown";
    public static final String REQUEST_PLAN = "request_plan";
    public static final String REVIEW_PLAN = "review_plan";

    private static final String PREFIX_REQUEST_ID = "req_";

    private ProtocolTools() {}

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        return List.of(
                Tools.spec(REQUEST_SHUTDOWN,
                        "Send a graceful shutdown_request to a teammate.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "teammate", Map.of("type", "string")),
                                "required", List.of("teammate"))),
                Tools.spec(REQUEST_PLAN,
                        "Ask a teammate to submit a plan.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "teammate", Map.of("type", "string"),
                                        "task", Map.of("type", "string")),
                                "required", List.of("teammate", "task"))),
                Tools.spec(REVIEW_PLAN,
                        "Approve or reject a plan by request_id.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "request_id", Map.of("type", "string"),
                                        "approve", Map.of("type", "boolean"),
                                        "feedback", Map.of("type", "string")),
                                "required", List.of("request_id", "approve"))));
    }

    public static Map<String, ToolHandler> handlers(ProtocolRegistry registry,
                                                   MessageBus bus,
                                                   String leadName) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put(REQUEST_SHUTDOWN, args -> {
            String teammate = asString(args, "teammate");
            if (teammate == null || teammate.isBlank()) return "Error: 'teammate' is required";
            String reqId = newRequestId();
            registry.put(new ProtocolState(reqId,
                    ProtocolState.TYPE_SHUTDOWN,
                    leadName, teammate,
                    ProtocolState.STATUS_PENDING, "", nowSeconds()));
            Map<String, Object> meta = Map.of("request_id", reqId);
            bus.send(leadName, teammate, "Please shut down gracefully.",
                    Message.TYPE_SHUTDOWN_REQUEST, meta);
            System.out.println("[protocol] shutdown_request → " + teammate + " (" + reqId + ")");
            return "Shutdown request sent to " + teammate + " (req: " + reqId + ")";
        });

        map.put(REQUEST_PLAN, args -> {
            String teammate = asString(args, "teammate");
            String task = asString(args, "task");
            if (teammate == null || teammate.isBlank()) return "Error: 'teammate' is required";
            if (task == null || task.isBlank()) return "Error: 'task' is required";
            bus.send(leadName, teammate, "Please submit a plan for: " + task,
                    Message.TYPE_MESSAGE);
            return "Asked " + teammate + " to submit a plan";
        });

        map.put(REVIEW_PLAN, args -> {
            String reqId = asString(args, "request_id");
            Boolean approveObj = asBoolean(args, "approve");
            String feedback = asString(args, "feedback");
            if (reqId == null || reqId.isBlank()) return "Error: 'request_id' is required";
            if (approveObj == null) return "Error: 'approve' is required";
            ProtocolState state = registry.get(reqId);
            if (state == null) return "Error: Request " + reqId + " not found";
            if (!state.isPending()) return "Error: Request " + reqId + " already " + state.status();
            String responseType = Message.TYPE_PLAN_RESPONSE;
            registry.matchResponse(responseType, reqId, approveObj);
            String content = feedback != null && !feedback.isBlank()
                    ? feedback
                    : (approveObj ? "Approved" : "Rejected");
            Map<String, Object> meta = Map.of("request_id", reqId, "approve", approveObj);
            bus.send(leadName, state.sender(), content, responseType, meta);
            System.out.println("[protocol] plan " + (approveObj ? "approved" : "rejected") + " (" + reqId + ")");
            return "Plan " + (approveObj ? "approved" : "rejected") + " (" + reqId + ")";
        });

        return map;
    }

    public static String teammateSubmitPlan(ProtocolRegistry registry,
                                            MessageBus bus,
                                            String fromName,
                                            String plan) {
        String reqId = newRequestId();
        registry.put(new ProtocolState(reqId,
                ProtocolState.TYPE_PLAN_APPROVAL,
                fromName, "lead",
                ProtocolState.STATUS_PENDING, plan, nowSeconds()));
        Map<String, Object> meta = Map.of("request_id", reqId);
        bus.send(fromName, "lead", plan,
                Message.TYPE_PLAN_REQUEST, meta);
        return reqId;
    }

    public static String newRequestId() {
        return PREFIX_REQUEST_ID + ThreadLocalRandom.current().nextInt(0, 1_000_000);
    }

    private static double nowSeconds() {
        return System.currentTimeMillis() / 1000.0;
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }

    private static Boolean asBoolean(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s);
        return null;
    }
}
