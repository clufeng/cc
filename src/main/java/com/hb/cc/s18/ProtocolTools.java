package com.hb.cc.s18;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Three Lead-side protocol tools added in s16:
 * <ul>
 *   <li>{@code request_shutdown(teammate)} -- create a pending
 *       {@code shutdown} request, send a {@code shutdown_request}
 *       to the teammate's mailbox. The teammate's
 *       {@code TeammateRunner} handles it on the next inbox poll
 *       (sends ack and exits).</li>
 *   <li>{@code request_plan(teammate, task)} -- send a normal
 *       message asking the teammate to submit a plan. The teammate
 *       uses its {@code submit_plan} tool to respond.</li>
 *   <li>{@code review_plan(request_id, approve, feedback)} --
 *       resolve a pending {@code plan_approval} request, send a
 *       {@code plan_approval_response} back to the teammate. The
 *       teammate's runner injects a {@code [Plan approved]} or
 *       {@code [Plan rejected]} message into its history.</li>
 * </ul>
 *
 * <p>Wire format: the Lead↔teammate protocol uses the {@code request_id}
 * metadata field for correlation. {@link ProtocolRegistry#matchResponse}
 * routes incoming responses by request_id on the Lead side; the
 * teammate's runner matches by the same field on its side.
 */
public final class ProtocolTools {

    public static final String REQUEST_SHUTDOWN = "request_shutdown";
    public static final String REQUEST_PLAN = "request_plan";
    public static final String REVIEW_PLAN = "review_plan";

    private static final String PREFIX_REQUEST_ID = "req_";

    private ProtocolTools() {}

    public static List<ToolSpecification> specifications() {
        ToolSpecification requestShutdown = ToolSpecification.builder()
                .name(REQUEST_SHUTDOWN)
                .description("Send a graceful shutdown_request to a teammate. "
                        + "The teammate will ack and exit on its next inbox poll.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("teammate",
                                "Name of the teammate to shut down")
                        .required("teammate")
                        .build())
                .build();

        ToolSpecification requestPlan = ToolSpecification.builder()
                .name(REQUEST_PLAN)
                .description("Ask a teammate to submit a plan for review.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("teammate", "Teammate name")
                        .addStringProperty("task", "Task description for the plan")
                        .required("teammate", "task")
                        .build())
                .build();

        ToolSpecification reviewPlan = ToolSpecification.builder()
                .name(REVIEW_PLAN)
                .description("Approve or reject a submitted plan by request_id. "
                        + "Sends a plan_approval_response to the teammate.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("request_id",
                                "The request_id returned by submit_plan")
                        .addBooleanProperty("approve",
                                "true to approve, false to reject")
                        .addStringProperty("feedback",
                                "Optional feedback for the teammate")
                        .required("request_id", "approve")
                        .build())
                .build();

        return List.of(requestShutdown, requestPlan, reviewPlan);
    }

    public static Map<String, ToolHandler> handlers(ProtocolRegistry registry,
                                                   MessageBus bus,
                                                   String leadName) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put(REQUEST_SHUTDOWN, args -> {
            String teammate = asString(args, "teammate");
            if (teammate == null || teammate.isBlank()) {
                return "Error: 'teammate' is required";
            }
            String reqId = newRequestId();
            registry.put(new ProtocolState(reqId,
                    ProtocolState.TYPE_SHUTDOWN,
                    leadName, teammate,
                    ProtocolState.STATUS_PENDING, "", nowSeconds()));
            Map<String, Object> meta = Map.of("request_id", reqId);
            bus.send(leadName, teammate, "Please shut down gracefully.",
                    Message.TYPE_SHUTDOWN_REQUEST, meta);
            System.out.println("[protocol] shutdown_request → " + teammate
                    + " (" + reqId + ")");
            return "Shutdown request sent to " + teammate + " (req: " + reqId + ")";
        });

        map.put(REQUEST_PLAN, args -> {
            String teammate = asString(args, "teammate");
            String task = asString(args, "task");
            if (teammate == null || teammate.isBlank()) {
                return "Error: 'teammate' is required";
            }
            if (task == null || task.isBlank()) {
                return "Error: 'task' is required";
            }
            // request_plan is just a hint message; the plan arrives
            // when the teammate calls submit_plan, which creates the
            // ProtocolState and gets a request_id.
            bus.send(leadName, teammate, "Please submit a plan for: " + task,
                    Message.TYPE_MESSAGE);
            return "Asked " + teammate + " to submit a plan";
        });

        map.put(REVIEW_PLAN, args -> {
            String reqId = asString(args, "request_id");
            Boolean approveObj = asBoolean(args, "approve");
            String feedback = asString(args, "feedback");
            if (reqId == null || reqId.isBlank()) {
                return "Error: 'request_id' is required";
            }
            if (approveObj == null) {
                return "Error: 'approve' is required";
            }
            ProtocolState state = registry.get(reqId);
            if (state == null) {
                return "Error: Request " + reqId + " not found";
            }
            if (!state.isPending()) {
                return "Error: Request " + reqId + " already " + state.status();
            }
            // Update Lead-side state and notify teammate.
            // We pass the response_type explicitly; matchResponse
            // validates type matching against the request's type.
            String responseType = Message.TYPE_PLAN_RESPONSE;
            registry.matchResponse(responseType, reqId, approveObj);
            String content = feedback != null && !feedback.isBlank()
                    ? feedback
                    : (approveObj ? "Approved" : "Rejected");
            Map<String, Object> meta = Map.of(
                    "request_id", reqId,
                    "approve", approveObj);
            bus.send(leadName, state.sender(), content, responseType, meta);
            System.out.println("[protocol] plan "
                    + (approveObj ? "approved" : "rejected")
                    + " (" + reqId + ")");
            return "Plan " + (approveObj ? "approved" : "rejected")
                    + " (" + reqId + ")";
        });

        return map;
    }

    /** Teammate-side helper: build a request_id, register a plan request,
     *  and send the plan_approval_request message. Used by the
     *  submit_plan teammate tool. */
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

    // ----- helpers ------------------------------------------------------

    /** Generate a request id like {@code req_042857}. */
    public static String newRequestId() {
        return PREFIX_REQUEST_ID
                + ThreadLocalRandom.current().nextInt(0, 1_000_000);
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